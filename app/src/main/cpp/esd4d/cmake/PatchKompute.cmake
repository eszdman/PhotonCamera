#
# Created by eszdman on 19.11.2026.
#

# FetchContent may repeat the patch step when reconfiguring an existing build.
# Keep git from discovering a parent PhotonCamera checkout for in-tree builds.
get_filename_component(source_dir "." REALPATH)
get_filename_component(ENV_CEILING "${source_dir}" DIRECTORY)
set(ENV{GIT_CEILING_DIRECTORIES} "${ENV_CEILING}")
string(REPLACE "," ";" patch_names "${PATCH_NAMES}")
# An incremental patch may replace context added by earlier patches. Find the
# newest applied patch so both fully patched trees and older tips can be reused.
if(DEFINED PATCH_SERIES_TIP)
    set(candidates ${patch_names})
    list(REVERSE candidates)
    foreach(name IN LISTS candidates)
        execute_process(COMMAND "${GIT}" apply --reverse --check "${CMAKE_CURRENT_LIST_DIR}/kompute-${name}.patch"
                        RESULT_VARIABLE already_applied ERROR_QUIET)
        if(already_applied EQUAL 0)
            if(name STREQUAL PATCH_SERIES_TIP)
                return()
            endif()
            list(FIND patch_names "${name}" applied_index)
            math(EXPR first_pending "${applied_index} + 1")
            list(SUBLIST patch_names "${first_pending}" -1 patch_names)
            break()
        endif()
    endforeach()
endif()
foreach(name IN LISTS patch_names)
    set(patch "${CMAKE_CURRENT_LIST_DIR}/kompute-${name}.patch")
    execute_process(COMMAND "${GIT}" apply --reverse --check "${patch}"
                    RESULT_VARIABLE already_applied ERROR_QUIET)
    if(NOT already_applied EQUAL 0)
        execute_process(COMMAND "${GIT}" apply "${patch}" COMMAND_ERROR_IS_FATAL ANY)
    endif()
endforeach()
