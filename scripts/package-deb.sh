#!/usr/bin/env bash
#
# Builds a Debian package of the desktop app, for amd64. It installs nothing, and needs no root.
#
# Usage: scripts/package-deb.sh <output directory>
#
# The directory gets passkmp_<version>_amd64.deb, with the version in packaging/version. One that is there already is
# replaced.
#
# The package depends on the system libraries of the distribution that this runs on, so it is for that one and later.
#
# scripts/licences.py must find nothing wrong with packaging/licences, which names what the package contains.
#
# Needs dpkg-deb, and Python 3.11 or later. With dpkg-shlibdeps, from dpkg-dev, it finds the libraries itself.
# scripts/java.py gets the JDK that packaging/java names, whatever JAVA_HOME is.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -eq 1 && -n "$1" && "$1" != -* ]] || fail "Usage: scripts/package-deb.sh <output directory>" 2
output="$1"
[[ "$output" == /* ]] || output="$PWD/$output"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
for command in dpkg-deb python3; do
    command -v "$command" > /dev/null || fail "$command is missing"
done
version="$(< "$root/packaging/version")"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "packaging/version isn't like 1.2.3: $version"
"$root/scripts/licences.py"

work=
cleanup() {
    [[ -z "$work" ]] || rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -p -- "$root/build" "$output"
work="$(mktemp -d "$root/build/package-deb.XXXXXXXXXX")"
JAVA_HOME="$("$root/scripts/java.py" home)"
export JAVA_HOME
"$root/scripts/build-image.sh" "$work/image" "$version"

# --- The files ---

package="$work/package"
app="$package/usr/lib/passkmp"
mkdir -p -- "$package/DEBIAN" "$package/usr/lib"
mv -- "$work/image/passkmp-app" "$app"
# The command finds the app in ../lib/passkmp, seen from itself.
install -D -m 755 -- "$work/image/passkmp" "$package/usr/bin/passkmp"
install -D -m 644 -t "$package/usr/share/applications" -- "$root/packaging/passkmp.desktop"
install -D -m 644 -t "$package/usr/share/icons/hicolor/scalable/apps" -- "$root/packaging/passkmp.svg"
install -D -m 644 -t "$package/usr/share/doc/passkmp" -- "$root/packaging/copyright"

# --- Its licences ---

mapfile -t named < <(grep -oE 'usr/lib/passkmp/lib/app/[^ ]+' "$package/usr/share/doc/passkmp/copyright")
for jar in "$app"/lib/app/*.jar; do
    file="${jar#"$package/"}"
    found=
    for pattern in "${named[@]}"; do
        # Without quotes, as it is a pattern.
        if [[ "$file" == $pattern ]]; then found=yes; fi
    done
    [[ -n "$found" ]] || fail "Nothing in packaging/licences/components.toml names $file. Add it there, with its
licence, and run scripts/licences.py --write."
done

# --- What it needs ---

find_depends() {
    local libs="$app/lib/runtime/lib" file binaries=()
    # Compose brings this one in a jar, and unpacks it when it starts.
    mkdir -p -- "$work/skiko" "$work/shlibdeps/debian"
    (cd "$work/skiko" && "$work/image/jdk/bin/jar" --extract \
        --file "$(echo "$app"/lib/app/skiko-awt-runtime-*.jar)" libskiko-linux-x64.so)
    [[ -f "$work/skiko/libskiko-linux-x64.so" ]] || fail "Found no native library of Skiko"
    while IFS= read -r -d '' file; do
        if [[ "$(head -c 4 -- "$file" | tr -d '\0')" == $'\x7fELF' ]]; then binaries+=("$file"); fi
    done < <(find "$app" "$package/usr/bin" "$work/skiko" -type f -print0)
    # It reads the names of the packages from here, and nothing else.
    printf 'Source: passkmp\n\nPackage: passkmp\nArchitecture: amd64\n' > "$work/shlibdeps/debian/control"
    (cd "$work/shlibdeps" && dpkg-shlibdeps -O "-l$libs" "-l$libs/server" "${binaries[@]}" 2> "$work/shlibdeps/log") |
        sed -n 's/^shlibs:Depends=//p'
}
if command -v dpkg-shlibdeps > /dev/null; then
    depends="$(find_depends)" || depends=
    if [[ -z "$depends" ]]; then
        cat -- "$work/shlibdeps/log" >&2 || true
        fail "dpkg-shlibdeps didn't find what the package depends on"
    fi
else
    # What it found on Ubuntu 26.04.
    depends="libasound2t64 (>= 1.0.16) | libasound2 (>= 1.0.16), libc6 (>= 2.34), libcrypt1 (>= 1:4.1.0)"
    depends+=", libfontconfig1 (>= 2.12.6), libgcc-s1 (>= 4.2), libgl1, libstdc++6 (>= 6), libx11-6, libxext6, libxi6"
    depends+=", libxrender1 (>= 1:0.9.12), libxtst6 (>= 2:1.2.5)"
    echo "dpkg-shlibdeps is missing, so the package depends on what this script lists"
fi

# --- The package ---

cat > "$package/DEBIAN/control" <<CONTROL
Package: passkmp
Version: $version
Architecture: amd64
Maintainer: Alexander Hoem Rosbach <alexander@rosbach.no>
Homepage: https://github.com/mapster/pass-kmp
Installed-Size: $(du -sk --apparent-size -- "$package/usr" | cut -f 1)
Depends: $depends
Recommends: pcscd
Section: utils
Priority: optional
Description: password manager for pass stores, with the key on a YubiKey
 Finds and copies the passwords in a store of pass, the standard unix password
 manager, whose key is on a YubiKey. It syncs the store with a git host. It
 needs no gpg, git or ssh on the computer, and no other Java.
CONTROL

# Whatever the umask was here.
chmod -R u=rwX,go=rX -- "$package"
deb="passkmp_${version}_amd64.deb"
dpkg-deb --root-owner-group --build "$package" "$work/$deb"
mv -f -- "$work/$deb" "$output/$deb"
echo "Made $output/$deb"
