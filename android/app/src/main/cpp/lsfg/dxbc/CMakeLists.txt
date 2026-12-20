# ARMFlash: ARMSX2's copy of this tree (platforms/android/app/src/main/cpp/3rdparty/dxbc, the same
# as ARMSX3's 3rdparty/dxbc), taken unchanged; only this build file is ARMFlash's.
#
# DXVK's DXBC -> SPIR-V translator, as packaged by github.com/PancakeTAS/dxbc (78ab59a8), zlib
# licence (LICENSE.md). Used to turn the compute shaders in the user's own Lossless.dll into
# SPIR-V on the device: Lossless Scaling 3.3 no longer ships ready-made SPIR-V, and LSFG 4 never
# did. Nothing from Lossless Scaling is in this directory.
#
# Altered from the original by ARMSX2 (marked "ARMSX2:" in the source):
#  - the D3D11 minimum-precision operand hint is decoded instead of dropped, and the ALU results
#    of min16float instructions are decorated RelaxedPrecision, so drivers that honour mediump
#    run the shaders at the half precision they were written for;
#  - util_small_vector.h: an lzcnt call made unambiguous;
#  - armsx2/: the exception boundary frame generation calls through.

file(GLOB ARMFLASH_DXBC_SOURCES CONFIGURE_DEPENDS
	"${CMAKE_CURRENT_SOURCE_DIR}/src/dxbc/*.cpp"
	"${CMAKE_CURRENT_SOURCE_DIR}/src/spirv/*.cpp"
	"${CMAKE_CURRENT_SOURCE_DIR}/src/util/*.cpp")

add_library(armflash_dxbc STATIC ${ARMFLASH_DXBC_SOURCES} armsx2/dxbc_translate.cpp)
set_target_properties(armflash_dxbc PROPERTIES
	CXX_STANDARD 20
	CXX_STANDARD_REQUIRED ON
	POSITION_INDEPENDENT_CODE ON
	CXX_VISIBILITY_PRESET hidden
	VISIBILITY_INLINES_HIDDEN ON)
target_include_directories(armflash_dxbc SYSTEM PRIVATE
	include/dxbc include/spirv include/util include/dxvk)
# Frame generation includes armsx2/dxbc_translate.h and needs nothing else from here.
target_include_directories(armflash_dxbc INTERFACE armsx2)
# The translator throws; armsx2/dxbc_translate.cpp catches everything and answers with a bool.
# Vulkan's headers come from the NDK.
target_compile_options(armflash_dxbc PRIVATE -fexceptions -w)
