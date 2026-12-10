# FetchContent can rerun PATCH_COMMAND in an already patched source tree.
# Do not let git pick up the parent PhotonCamera checkout in an in-tree build.
get_filename_component(source_dir "." REALPATH)
get_filename_component(parent_dir "${source_dir}" DIRECTORY)
set(ENV{GIT_CEILING_DIRECTORIES} "${parent_dir}")
set(patch "${CMAKE_CURRENT_LIST_DIR}/craw-writer-fd.patch")
execute_process(COMMAND "${GIT_EXECUTABLE}" apply --reverse --check "${patch}"
    RESULT_VARIABLE already_applied ERROR_QUIET)
if(NOT already_applied EQUAL 0)
    execute_process(COMMAND "${GIT_EXECUTABLE}" apply "${patch}" COMMAND_ERROR_IS_FATAL ANY)
endif()
