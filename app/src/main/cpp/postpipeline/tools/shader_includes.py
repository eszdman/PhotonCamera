#
# Created by eszdman on 21.11.2026.
#

"""Expand GLSL includes and record transitive post shader dependencies for CMake."""
import re

DIRECTIVE = re.compile(r'^[ \t]*#include\s+(?:<([^>]+)>|"([^"]+)")[ \t]*(?://[^\n]*)?$', re.M)


def expand(path, root, dependencies, parents=()):
    path = path.resolve()
    if path in parents:
        raise ValueError("Cyclic GLSL include: " + " -> ".join(map(str, (*parents, path))))
    dependencies.add(path)
    def include(match):
        common, local = match.groups()
        source = root / common if common else path.parent / local
        return expand(source, root, dependencies, (*parents, path))
    return DIRECTIVE.sub(include, path.read_text())


def write_if_changed(path, content):
    if not path.exists() or path.read_text() != content:
        path.write_text(content)
