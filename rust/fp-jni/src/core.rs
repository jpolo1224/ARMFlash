//! The app's native core, in plain Rust so it can be tested on the host.
//!
//! The database is Flashpoint's own `flashpoint-archive` crate (the library the desktop
//! launcher runs on), so search syntax, filters, sorting and paging behave exactly like the
//! launcher. Everything crosses to Kotlin as JSON strings.

use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock, RwLock};

use flashpoint_archive::game::search::{GameFilter, GameSearchDirection, GameSearchOffset, GameSearchSortable};
use flashpoint_archive::game_data::PartialGameData;
use flashpoint_archive::FlashpointArchive;
use fp_proxy::{Config, GameServer, ProxyHandle};
use serde::Deserialize;
use serde_json::json;

pub type Res = Result<String, String>;

pub(crate) fn rt() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("fp-db")
            .enable_all()
            .build()
            .expect("tokio runtime")
    })
}

fn db() -> &'static RwLock<Option<FlashpointArchive>> {
    static DB: OnceLock<RwLock<Option<FlashpointArchive>>> = OnceLock::new();
    DB.get_or_init(|| RwLock::new(None))
}

pub(crate) fn with_db<T>(f: impl FnOnce(&FlashpointArchive) -> Result<T, String>) -> Result<T, String> {
    let guard = db().read().map_err(|_| "database lock poisoned".to_string())?;
    let fp = guard.as_ref().ok_or_else(|| "no database loaded".to_string())?;
    f(fp)
}

fn e<E: std::fmt::Display>(err: E) -> String {
    err.to_string()
}

/// Open (and migrate, like the launcher does) a flashpoint.sqlite. `:memory:` for tests.
fn db_path() -> &'static RwLock<String> {
    static P: OnceLock<RwLock<String>> = OnceLock::new();
    P.get_or_init(|| RwLock::new(String::new()))
}

pub fn open_database(path: &str) -> Res {
    if let Ok(mut p) = db_path().write() {
        *p = path.to_string();
    }
    let mut fp = FlashpointArchive::new();
    fp.load_database(path).map_err(e)?;
    let count = rt().block_on(fp.count_games()).map_err(e)?;
    *db().write().map_err(|_| "database lock poisoned")? = Some(fp);
    Ok(json!({ "games": count }).to_string())
}

/// Search options the launcher's browse page sets outside the search box.
#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct SearchOpts {
    pub installed: Option<bool>,
    /// TITLE, DEVELOPER, PUBLISHER, SERIES, PLATFORM, DATEADDED, DATEMODIFIED, RELEASEDATE,
    /// LASTPLAYED, PLAYTIME, RANDOM, CUSTOM
    pub order: Option<String>,
    pub descending: bool,
    pub platforms: Option<Vec<String>>,
    /// Playlist order (CUSTOM sort) or restriction to a playlist's games.
    pub ids: Option<Vec<String>>,
    pub tag_blacklist: Option<Vec<String>>,
    /// Games the tag filter also leaves out (ones Flashpoint has none of its tags on).
    pub hide_ids: Option<Vec<String>>,
    /// Library: "arcade" (Games tab) or "theatre" (Animations tab).
    pub library: Option<String>,
    /// Only games that have been played (the Home page's Play History).
    pub played: bool,
    /// Keyset offset: the last game of the previous page (`{"value", "title", "id"}`).
    pub after: Option<PageMark>,
}

#[derive(Deserialize, Clone)]
pub struct PageMark {
    pub value: serde_json::Value,
    pub title: String,
    pub id: String,
}

fn sortable(s: Option<&str>) -> GameSearchSortable {
    match s.unwrap_or("TITLE").to_ascii_uppercase().as_str() {
        "DEVELOPER" => GameSearchSortable::DEVELOPER,
        "PUBLISHER" => GameSearchSortable::PUBLISHER,
        "SERIES" => GameSearchSortable::SERIES,
        "PLATFORM" => GameSearchSortable::PLATFORM,
        "DATEADDED" => GameSearchSortable::DATEADDED,
        "DATEMODIFIED" => GameSearchSortable::DATEMODIFIED,
        "RELEASEDATE" => GameSearchSortable::RELEASEDATE,
        "LASTPLAYED" => GameSearchSortable::LASTPLAYED,
        "PLAYTIME" => GameSearchSortable::PLAYTIME,
        "RANDOM" => GameSearchSortable::RANDOM,
        "CUSTOM" => GameSearchSortable::CUSTOM,
        _ => GameSearchSortable::TITLE,
    }
}

/// Fill the database's tag filter table for [tags]: every search with a tag filter (the Extreme
/// tags) keeps only the games listed there. The crate's own index and random searches never
/// fill it: they pass the tags in a field its fill step clears first. So the table stayed empty
/// and a filtered search found nothing. The crate refills it only when the tags or the games
/// (a sync) changed. The lock stops two searches filling it at once (its ids are a primary key).
///
/// [hide] leave the table too, so every filtered search (pages, totals, random picks) leaves
/// them out in the database. The crate's id blacklist cannot: its SQL ORs the id test with a
/// redirect test that every game passes.
fn ensure_tag_filter(fp: &FlashpointArchive, tags: &[String], hide: &[String]) {
    static FILL: Mutex<Option<(String, rusqlite::Connection)>> = Mutex::new(None);
    let mut conn = FILL.lock().unwrap_or_else(|p| p.into_inner());
    // While a game info update runs, every change it applies marks the table dirty, and each
    // search refilled all of it (seconds of writing on 200,000 games). That held the database
    // long enough for the update's own writes to give up ("database is locked"). Searches keep
    // the table they have until the update ends; games it adds stay out of filtered lists
    // meanwhile (never Extreme ones in), and the first search after it refills the table once.
    if crate::sync::running() && tag_filter_built(fp) {
        return;
    }
    let mut f = flashpoint_archive::game::search::GameSearch::default();
    f.with_tag_filter = Some(tags.to_vec());
    if let Err(err) = rt().block_on(fp.new_tag_filter_index(&mut f)) {
        log::warn!("tag filter: {err}");
        return;
    }
    if hide.is_empty() {
        return;
    }
    let path = db_path().read().map(|p| p.clone()).unwrap_or_default();
    if conn.as_ref().map(|(p, _)| p != &path).unwrap_or(true) {
        *conn = rusqlite::Connection::open(&path)
            .and_then(|c| c.busy_timeout(std::time::Duration::from_secs(5)).map(|_| c))
            .map(|c| (path.clone(), c))
            .map_err(|err| log::warn!("tag filter hide: {err}"))
            .ok();
    }
    if let Some((_, c)) = conn.as_ref() {
        for id in hide {
            if let Err(err) = c.execute("DELETE FROM tag_filter_index WHERE id = ?1", [id]) {
                log::warn!("tag filter hide {id}: {err}");
            }
        }
    }
}

/// The tag filter table has been filled before (for some tags), so a search can use it as it is.
fn tag_filter_built(_fp: &FlashpointArchive) -> bool {
    side_connection()
        .and_then(|c| c.query_row("SELECT count(*) FROM tag_filter_index_info", [], |r| r.get::<_, i64>(0)).map_err(e))
        .map(|n| n > 0)
        .unwrap_or(false)
}

fn build_search(fp: &FlashpointArchive, input: &str, opts: &SearchOpts, limit: i64) -> flashpoint_archive::game::search::GameSearch {
    let mut s = fp.parse_user_input(input).search;
    s.limit = limit;
    s.slim = true;
    s.order.column = sortable(opts.order.as_deref());
    s.order.direction = if opts.descending { GameSearchDirection::DESC } else { GameSearchDirection::ASC };
    if let Some(i) = opts.installed {
        s.filter.bool_comp.installed = Some(i);
    }
    if let Some(p) = &opts.platforms {
        if !p.is_empty() {
            // Any of these platforms, in a group of its own: the crate's match_any applies to
            // the whole filter it is set on, so setting it here made every other condition
            // optional too (games or Extreme tags OR one of the platforms).
            let mut any = GameFilter::default();
            any.exact_whitelist.platforms = Some(p.clone());
            any.match_any = true;
            s.filter.subfilters.push(any);
        }
    }
    if let Some(ids) = &opts.ids {
        s.filter.exact_whitelist.id = Some(ids.clone());
        if s.order.column == GameSearchSortable::CUSTOM {
            s.custom_id_order = Some(ids.clone());
        }
    }
    if let Some(tb) = &opts.tag_blacklist {
        if !tb.is_empty() {
            ensure_tag_filter(fp, tb, opts.hide_ids.as_deref().unwrap_or_default());
            s.with_tag_filter = Some(tb.clone());
        }
    }
    if let Some(lib) = opts.library.as_ref().filter(|l| !l.is_empty()) {
        s.filter.exact_whitelist.library = Some(vec![lib.clone()]);
    }
    if opts.played {
        s.filter.higher_than.playcount = Some(0);
    }
    if let Some(a) = &opts.after {
        s.offset = Some(GameSearchOffset { value: a.value.clone(), title: a.title.clone(), game_id: a.id.clone() });
    }
    s
}

/// Total plus the keyset mark that ends every page, so the grid can jump to any page.
pub fn search_index(input: &str, opts_json: &str, page_size: i64) -> Res {
    let opts: SearchOpts = serde_json::from_str(opts_json).unwrap_or_default();
    with_db(|fp| {
        let mut s = build_search(fp, input, &opts, page_size);
        let total = rt().block_on(fp.search_games_total(&s)).map_err(e)?;
        let marks = rt().block_on(fp.search_games_index(&mut s, None)).map_err(e)?;
        let marks: Vec<_> = marks.into_iter().map(|m| json!({ "value": m.order_val, "title": m.title, "id": m.id })).collect();
        Ok(json!({ "total": total, "pageSize": page_size, "marks": marks }).to_string())
    })
}

/// How many games these options find (Home's "N games").
pub fn search_total(opts_json: &str) -> Res {
    let opts: SearchOpts = serde_json::from_str(opts_json).unwrap_or_default();
    with_db(|fp| {
        let s = build_search(fp, "", &opts, 1);
        let total = rt().block_on(fp.search_games_total(&s)).map_err(e)?;
        Ok(json!({ "total": total }).to_string())
    })
}

pub fn search_page(input: &str, opts_json: &str, page_size: i64) -> Res {
    let opts: SearchOpts = serde_json::from_str(opts_json).unwrap_or_default();
    with_db(|fp| {
        let s = build_search(fp, input, &opts, page_size);
        let games = rt().block_on(fp.search_games(&s)).map_err(e)?;
        serde_json::to_string(&games).map_err(e)
    })
}

/// Random picks (the Home page), honouring the same filters as a search.
pub fn random_games(opts_json: &str, count: i64) -> Res {
    let opts: SearchOpts = serde_json::from_str(opts_json).unwrap_or_default();
    with_db(|fp| {
        let s = build_search(fp, "", &opts, count);
        let games = rt().block_on(fp.search_games_random(&s, count)).map_err(e)?;
        serde_json::to_string(&games).map_err(e)
    })
}

/// One game with its data packs and additional apps, for the details panel.
pub fn find_game(id: &str) -> Res {
    with_db(|fp| {
        let Some(mut g) = rt().block_on(fp.find_game(id)).map_err(e)? else {
            return Ok("null".into());
        };
        if g.game_data.is_none() {
            g.game_data = Some(rt().block_on(fp.find_game_data(id)).map_err(e)?);
        }
        serde_json::to_string(&g).map_err(e)
    })
}

pub fn platforms() -> Res {
    with_db(|fp| {
        let p = rt().block_on(fp.find_all_platforms()).map_err(e)?;
        let names: Vec<_> = p.into_iter().map(|t| t.name).collect();
        serde_json::to_string(&names).map_err(e)
    })
}

/// The platforms with at least one game for these options (the tab and filters the grid uses),
/// counted by the same search the grid runs, so no platform in the list leads to an empty grid.
/// The options' own platforms are the ones to count (all of the database's when it has none).
pub fn platforms_with_games(opts_json: &str) -> Res {
    let mut opts: SearchOpts = serde_json::from_str(opts_json).unwrap_or_default();
    let wanted = opts.platforms.take().filter(|p| !p.is_empty());
    with_db(|fp| {
        let candidates = match &wanted {
            Some(p) => p.clone(),
            None => rt().block_on(fp.find_all_platforms()).map_err(e)?.into_iter().map(|t| t.name).collect(),
        };
        let mut s = build_search(fp, "", &opts, 1);
        let mut names = Vec::new();
        for name in candidates {
            s.filter.exact_whitelist.platforms = Some(vec![name.clone()]);
            if rt().block_on(fp.search_games_total(&s)).map_err(e)? > 0 {
                names.push(name);
            }
        }
        serde_json::to_string(&names).map_err(e)
    })
}

/// Record a downloaded data pack, like the launcher's import step.
pub fn mark_data_on_disk(game_data_id: i64, path: &str) -> Res {
    with_db(|fp| {
        let Some(gd) = rt().block_on(fp.find_game_data_by_id(game_data_id)).map_err(e)? else {
            return Err(format!("no game data {game_data_id}"));
        };
        let mut p: PartialGameData = gd.into();
        p.present_on_disk = Some(true);
        p.path = Some(path.to_string());
        let saved = rt().block_on(fp.save_game_data(&p)).map_err(e)?;
        serde_json::to_string(&saved).map_err(e)
    })
}

/// Record that a data pack was deleted (uninstall): the game no longer counts as installed.
pub fn mark_data_off_disk(game_data_id: i64) -> Res {
    with_db(|fp| {
        let Some(gd) = rt().block_on(fp.find_game_data_by_id(game_data_id)).map_err(e)? else {
            return Err(format!("no game data {game_data_id}"));
        };
        let mut p: PartialGameData = gd.into();
        p.present_on_disk = Some(false);
        let saved = rt().block_on(fp.save_game_data(&p)).map_err(e)?;
        serde_json::to_string(&saved).map_err(e)
    })
}

pub fn optimize() -> Res {
    with_db(|fp| rt().block_on(fp.optimize_database()).map(|_| "{}".to_string()).map_err(e))
}

pub fn clear_playtime() -> Res {
    with_db(|fp| rt().block_on(fp.clear_playtime_tracking()).map(|_| "{}".to_string()).map_err(e))
}

/// Time played, without counting another play: the play itself is recorded when the game
/// starts (add_playtime with 0 s), so one that crashes or is swiped away still shows in Play
/// History. flashpoint-archive's own call always counts a play, hence this one UPDATE.
pub fn add_seconds(game_id: &str, seconds: i64) -> Res {
    let conn = side_connection()?;
    conn.execute("UPDATE game SET playtime = playtime + ?1 WHERE id = ?2", rusqlite::params![seconds, game_id]).map_err(e)?;
    Ok("{}".into())
}

/// A connection of its own to the open database, through this library's SQLite. Android's own
/// SQLite must never open the file while this one has it: the two don't see each other's
/// locks, and Android's closing can clear the WAL index this one has mapped (a SIGBUS in the
/// next search).
fn side_connection() -> Result<rusqlite::Connection, String> {
    let path = db_path().read().map_err(|_| "lock poisoned")?.clone();
    if path.is_empty() {
        return Err("no database loaded".into());
    }
    let conn = rusqlite::Connection::open(&path).map_err(e)?;
    conn.busy_timeout(std::time::Duration::from_secs(5)).map_err(e)?;
    Ok(conn)
}

/// The newest game change in the database (its games' dateModified as the server wrote them),
/// where a game info update picks up when no earlier update left its own mark.
pub fn newest_modified() -> Res {
    let conn = side_connection()?;
    let newest: Option<String> = conn.query_row("SELECT max(dateModified) FROM game", [], |r| r.get(0)).map_err(e)?;
    Ok(json!({ "newest": newest }).to_string())
}

/// The game data these games (a JSON list of ids) still need: their active data's sizes where
/// it is not on disk (presentOnDisk, as Installed and the desktop's estimate read it).
pub fn missing_data_size(ids_json: &str) -> Res {
    let ids: Vec<String> = serde_json::from_str(ids_json).map_err(e)?;
    let conn = side_connection()?;
    let mut bytes: i64 = 0;
    for chunk in ids.chunks(500) {
        let marks = vec!["?"; chunk.len()].join(",");
        let sql = format!(
            "SELECT coalesce(sum(d.size), 0) FROM game g JOIN game_data d ON d.id = g.activeDataId \
             WHERE d.presentOnDisk = 0 AND g.id IN ({marks})"
        );
        let n: i64 = conn.query_row(&sql, rusqlite::params_from_iter(chunk.iter()), |r| r.get(0)).map_err(e)?;
        bytes += n;
    }
    Ok(json!({ "bytes": bytes }).to_string())
}

pub fn add_playtime(game_id: &str, seconds: i64) -> Res {
    with_db(|fp| {
        rt().block_on(fp.add_game_playtime(game_id, seconds)).map_err(e)?;
        Ok("{}".into())
    })
}

// ---- game server --------------------------------------------------------------------

struct Proxy {
    server: Arc<GameServer>,
    handle: ProxyHandle,
    /// More ports serving the same server (see [proxy_start]).
    extra: Vec<ProxyHandle>,
}

fn proxy() -> &'static Mutex<Option<Proxy>> {
    static P: OnceLock<Mutex<Option<Proxy>>> = OnceLock::new();
    P.get_or_init(|| Mutex::new(None))
}

/// Start (or reconfigure) the game server. Returns the port.
pub fn proxy_start(port: u16, htdocs: &str, legacy_base: &str, cache_remote: bool, live_domains: &str) -> Result<u16, String> {
    let cfg = Config {
        htdocs: (!htdocs.is_empty()).then(|| htdocs.into()),
        legacy_base: (!legacy_base.is_empty()).then(|| legacy_base.to_string()),
        cache_remote,
        // "!site" marks a site the game runs from live, before its pack.
        live_domains: live_domains.split(',').map(|d| d.trim().trim_start_matches('!').to_ascii_lowercase()).filter(|d| !d.is_empty()).collect(),
        live_first: live_domains.split(',').map(str::trim).filter_map(|d| d.strip_prefix('!')).map(str::to_ascii_lowercase).filter(|d| !d.is_empty()).collect(),
    };
    let mut p = proxy().lock().map_err(|_| "proxy lock poisoned")?;
    if let Some(running) = p.as_mut() {
        running.server.set_config(cfg);
        // A player that needs a set port (Windows players use desktop Flashpoint's) after a game
        // that took any port (Ruffle, then a switch to Flash Player): serve that port too, from
        // the same server, so what is mounted stays mounted.
        if port != 0 && running.handle.port != port && !running.extra.iter().any(|h| h.port == port) {
            let h = fp_proxy::start(running.server.clone(), port).map_err(e)?;
            running.extra.push(h);
        }
        return Ok(if port != 0 { port } else { running.handle.port });
    }
    let server = GameServer::new(cfg);
    let handle = fp_proxy::start(server.clone(), port).map_err(e)?;
    let port = handle.port;
    *p = Some(Proxy { server, handle, extra: Vec::new() });
    Ok(port)
}

fn with_server<T>(f: impl FnOnce(&GameServer) -> Result<T, String>) -> Result<T, String> {
    let p = proxy().lock().map_err(|_| "proxy lock poisoned")?;
    let p = p.as_ref().ok_or("game server not started")?;
    f(&p.server)
}

/// Where PHP is, for the game server's PHP pages (empty `loader`: none).
pub fn proxy_php(loader: &str, home: &str, work: &str) -> Res {
    fp_proxy::php::set((!loader.is_empty()).then(|| fp_proxy::php::Php { loader: loader.into(), home: home.into(), work: work.into() }));
    Ok(json!({ "php": !loader.is_empty() }).to_string())
}

pub fn proxy_mount(zip: &str) -> Res {
    with_server(|s| s.mount(Path::new(zip)).map(|n| json!({ "files": n }).to_string()).map_err(e))
}

pub fn proxy_unmount_all() {
    let _ = with_server(|s| {
        s.unmount_all();
        Ok(())
    });
}

/// In-process read for native players (Ruffle, ScummVM): no HTTP round trip.
pub fn proxy_read(url: &str) -> Option<Vec<u8>> {
    with_server(|s| Ok(s.read(url))).ok().flatten()
}

#[cfg(test)]
mod tests {
    use super::*;
    use flashpoint_archive::game::PartialGame;

    fn game(id: &str, title: &str, platform: &str) -> PartialGame {
        let mut g: PartialGame = serde_json::from_value(json!({ "id": id })).unwrap();
        g.title = Some(title.into());
        g.primary_platform = Some(platform.into());
        g.platforms = Some(serde_json::from_value(json!(platform)).unwrap());
        g.library = Some("arcade".into());
        g
    }

    #[test]
    fn launcher_search_and_paging() {
        open_database(":memory:").unwrap();
        with_db(|fp| {
            for (i, t) in ["Poptropica", "Super Mario 63", "Alien Hominid", "Age of War", "Antbuster"].iter().enumerate() {
                let p = if i == 1 { "HTML5" } else { "Flash" };
                rt().block_on(fp.create_game(&game(&format!("id-{i}"), t, p))).map_err(e)?;
            }
            Ok(())
        })
        .unwrap();

        let idx: serde_json::Value = serde_json::from_str(&search_index("", "{}", 2).unwrap()).unwrap();
        assert_eq!(idx["total"], 5);

        let page1: serde_json::Value = serde_json::from_str(&search_page("", "{}", 2).unwrap()).unwrap();
        let titles: Vec<_> = page1.as_array().unwrap().iter().map(|g| g["title"].as_str().unwrap().to_string()).collect();
        assert_eq!(titles, ["Age of War", "Alien Hominid"]);

        // Next page from the index mark, exactly as the grid will do it.
        let mark = &idx["marks"][0];
        let opts = json!({ "after": { "value": mark["value"], "title": mark["title"], "id": mark["id"] } }).to_string();
        let page2: serde_json::Value = serde_json::from_str(&search_page("", &opts, 2).unwrap()).unwrap();
        assert_eq!(page2[0]["title"], "Antbuster");

        // Launcher search syntax and the platform filter.
        let r: serde_json::Value = serde_json::from_str(&search_page("mario", "{}", 50).unwrap()).unwrap();
        assert_eq!(r.as_array().unwrap().len(), 1);
        let r: serde_json::Value = serde_json::from_str(&search_page("", r#"{"platforms":["HTML5"]}"#, 50).unwrap()).unwrap();
        assert_eq!(r[0]["title"], "Super Mario 63");

        let r: serde_json::Value = serde_json::from_str(&random_games(r#"{"library":"arcade"}"#, 3).unwrap()).unwrap();
        assert_eq!(r.as_array().unwrap().len(), 3);
        let r: serde_json::Value = serde_json::from_str(&search_page("", r#"{"library":"theatre"}"#, 50).unwrap()).unwrap();
        assert_eq!(r.as_array().unwrap().len(), 0);

        let g: serde_json::Value = serde_json::from_str(&find_game("id-0").unwrap()).unwrap();
        assert_eq!(g["title"], "Poptropica");

        // Several platforms at once stay one condition among the others: an animation on Flash
        // and a game on Unity both stay out of "games on Flash or HTML5".
        with_db(|fp| {
            let mut anim = game("id-anim", "Flash Cartoon", "Flash");
            anim.library = Some("theatre".into());
            rt().block_on(fp.create_game(&anim)).map_err(e)?;
            rt().block_on(fp.create_game(&game("id-unity", "Unity Racer", "Unity"))).map_err(e)?;
            Ok(())
        })
        .unwrap();
        let r: serde_json::Value =
            serde_json::from_str(&search_page("", r#"{"library":"arcade","platforms":["Flash","HTML5"]}"#, 50).unwrap()).unwrap();
        assert_eq!(r.as_array().unwrap().len(), 5);
        let r: serde_json::Value =
            serde_json::from_str(&platforms_with_games(r#"{"library":"arcade","platforms":["Flash","Unity","Java"]}"#).unwrap()).unwrap();
        assert_eq!(r, json!(["Flash", "Unity"]));
        let r: serde_json::Value = serde_json::from_str(&search_total(r#"{"library":"arcade","platforms":["Flash","HTML5"]}"#).unwrap()).unwrap();
        assert_eq!(r["total"], 5);
    }

    /// The Games tab's Popular query against a real database: FP_TEST_DB=<flashpoint.sqlite>
    /// FP_TEST_IDS=<comma-separated ids>.
    #[test]
    fn popular_query_real_db() {
        let (Ok(db), Ok(ids)) = (std::env::var("FP_TEST_DB"), std::env::var("FP_TEST_IDS")) else { return };
        open_database(&db).unwrap();
        let ids: Vec<&str> = ids.split(',').collect();
        for bl in [None, Some(vec!["Extreme"])] {
            let opts = serde_json::json!({ "ids": ids, "tagBlacklist": bl });
            match search_page("", &opts.to_string(), ids.len() as i64) {
                Ok(j) => {
                    let v: Vec<serde_json::Value> = serde_json::from_str(&j).unwrap();
                    eprintln!("blacklist {bl:?}: {} games; first {:?}", v.len(), v.first().map(|g| g["title"].clone()));
                }
                Err(e) => eprintln!("blacklist {bl:?}: ERROR {e}"),
            }
        }
    }

    /// The Extreme filter hides tagged games from every kind of search, from a cold start (no
    /// search run yet): FP_TEST_DB=<flashpoint.sqlite>.
    #[test]
    fn extreme_filter_real_db() {
        let Ok(db) = std::env::var("FP_TEST_DB") else { return };
        open_database(&db).unwrap();
        let bl = json!(["Adult", "Gore", "Necrophilia", "Sexual Content", "LEGACY-Extreme"]);
        let pedopriest = "d4295219-e61c-4952-b964-45c388f81e40";
        let titles = |q: &str, opts: serde_json::Value| -> Vec<String> {
            let v: Vec<serde_json::Value> = serde_json::from_str(&search_page(q, &opts.to_string(), 100).unwrap()).unwrap();
            v.iter().map(|g| g["title"].as_str().unwrap_or("").to_string()).collect()
        };
        let t = std::time::Instant::now();
        let hidden = titles("Dead Babies", json!({ "library": "arcade", "tagBlacklist": bl }));
        eprintln!("first filtered search (fills the table) in {:?}: {hidden:?}", t.elapsed());
        let all = titles("Dead Babies", json!({ "library": "arcade" }));
        eprintln!("unfiltered: {all:?}");
        assert!(all.iter().any(|t| t == "6 More Things To Do With Dead Babies!"));
        assert!(!hidden.iter().any(|t| t == "6 More Things To Do With Dead Babies!"));
        assert!(hidden.iter().any(|t| t == "Babies Dream of Dead Worlds"));

        let total = |opts: serde_json::Value| -> i64 {
            serde_json::from_str::<serde_json::Value>(&search_total(&opts.to_string()).unwrap()).unwrap()["total"].as_i64().unwrap()
        };
        let (open, filtered) = (total(json!({ "library": "arcade" })), total(json!({ "library": "arcade", "tagBlacklist": bl })));
        eprintln!("arcade: {open} games, {filtered} with the filter");
        assert!(filtered > 0 && filtered < open);
        let idx: serde_json::Value =
            serde_json::from_str(&search_index("", &json!({ "library": "arcade", "tagBlacklist": bl }).to_string(), 100).unwrap()).unwrap();
        assert_eq!(idx["total"].as_i64().unwrap(), filtered);

        // A game hidden by id: gone from pages and totals alike, and back without the filter.
        assert_eq!(titles("Pedopriest", json!({ "library": "arcade" })), vec!["Operation: Pedopriest"]);
        let with_hide = json!({ "library": "arcade", "tagBlacklist": bl, "hideIds": [pedopriest] });
        assert!(titles("Pedopriest", with_hide.clone()).is_empty());
        assert_eq!(total(with_hide.clone()), filtered - 1);
        let idx: serde_json::Value = serde_json::from_str(&search_index("Pedopriest", &with_hide.to_string(), 100).unwrap()).unwrap();
        assert_eq!(idx["total"].as_i64().unwrap(), 0);
        assert!(titles("Molleindustria", with_hide.clone()).iter().all(|t| t != "Operation: Pedopriest"));
        assert!(!titles("Molleindustria", with_hide.clone()).is_empty());

        let picks: Vec<serde_json::Value> =
            serde_json::from_str(&random_games(&json!({ "library": "arcade", "tagBlacklist": bl }).to_string(), 40).unwrap()).unwrap();
        assert_eq!(picks.len(), 40);
        let banned: Vec<String> = bl.as_array().unwrap().iter().map(|t| t.as_str().unwrap().to_lowercase()).collect();
        for g in &picks {
            let tags = g["tags"].as_str().or(g["tagsStr"].as_str()).unwrap_or("").to_lowercase();
            assert!(!tags.split(';').any(|t| banned.contains(&t.trim().to_string())), "{} has {tags}", g["title"]);
        }
    }

    /// The Platform filter's choices for the games tab: FP_TEST_DB=<flashpoint.sqlite>.
    #[test]
    fn platforms_real_db() {
        let Ok(db) = std::env::var("FP_TEST_DB") else { return };
        open_database(&db).unwrap();
        let t = std::time::Instant::now();
        let r = platforms_with_games(r#"{"library":"arcade"}"#);
        eprintln!("arcade platforms in {:?}: {:?}", t.elapsed(), r.as_ref().map(|j| serde_json::from_str::<Vec<String>>(j).map(|v| v.len())));
        let all: Vec<String> = serde_json::from_str(&platforms().unwrap()).unwrap_or_default();
        let arcade: Vec<String> = r.ok().and_then(|j| serde_json::from_str(&j).ok()).unwrap_or_default();
        eprintln!("all {} platforms; not in arcade: {:?}", all.len(), all.iter().filter(|p| !arcade.contains(p)).collect::<Vec<_>>());

        // The app's five platforms: the list, the whole tab, and a typed search.
        let opts = r#"{"library":"arcade","platforms":["Flash","HTML5","Java","Shockwave","PopCap Plugin"]}"#;
        let t = std::time::Instant::now();
        eprintln!("five: {:?} in {:?}", platforms_with_games(opts), t.elapsed());
        for q in ["", "mario"] {
            let t = std::time::Instant::now();
            let idx: serde_json::Value = serde_json::from_str(&search_index(q, opts, 120).unwrap()).unwrap();
            eprintln!("five-platform index {q:?}: {} games in {:?}", idx["total"], t.elapsed());
        }
    }
}
