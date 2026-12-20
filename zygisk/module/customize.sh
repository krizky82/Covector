SKIPUNZIP=1

# =========================================================
# Utils functions to extract and verify installation package

TMPDIR_FOR_VERIFY=$(mktemp -d "${TMPDIR:-/data/local/tmp}/.vunzip.XXXXXX") || abort "! Cannot create verification directory"
trap 'rm -rf "$TMPDIR_FOR_VERIFY"' EXIT

# Only a directory that is exactly one 32-char install token AND carries our marker is ours.
# A plain token-shaped name is not enough: it could belong to another component.
is_our_dir() {
  local n="${1##*/}" content
  case "$n" in (*[!a-z0-9]*|'') return 1 ;; esac
  [ "${#n}" -eq 32 ] || return 1
  # Accept the old .vector marker once, so upgrades still clean dirs from earlier installs.
  for marker in .covector .vector; do
    [ -f "$1/$marker" ] || continue
    content=$(cat "$1/$marker" 2>/dev/null)
    if [ "$content" = "covector" ] || [ "$content" = "vector" ]; then return 0; fi
  done
  return 1
}

abort_verify() {
  ui_print "*********************************************************"
  ui_print "! $1"
  ui_print "! This zip may be corrupted, please try downloading again"
  abort    "*********************************************************"
}

# Usage: extract <zip> <file> <target dir> [junk_paths: true|false]
extract() {
  local zip="$1"
  local file="$2"
  local dir="$3"
  local junk_paths="${4:-false}" # Defaults to false if not provided
  local opts="-o"
  local file_path hash_path file_basename

  file_basename=$(basename "$file")

  if [ "$junk_paths" = "true" ]; then
    opts="-oj"
    file_path="$dir/$file_basename"
    hash_path="${TMPDIR_FOR_VERIFY}/$file_basename.sha256"
  else
    file_path="$dir/$file"
    hash_path="${TMPDIR_FOR_VERIFY}/$file.sha256"
  fi

  # Extract the file and its hash
  unzip $opts "$zip" "$file" -d "$dir" >/dev/null 2>&1
  [ -f "$file_path" ] || abort_verify "Extracted $file does not exist"

  unzip $opts "$zip" "$file.sha256" -d "${TMPDIR_FOR_VERIFY}" >/dev/null 2>&1
  [ -f "$hash_path" ] || abort_verify "Hash file $file.sha256 does not exist"

  # Read the expected hash and verify it
  local expected_hash
  read -r expected_hash < "$hash_path"
  expected_hash="${expected_hash%% *}" # Strip anything after the actual hash string

  if ! echo "$expected_hash  $file_path" | sha256sum -c - >/dev/null; then
    abort_verify "Failed to verify $file"
  fi

  ui_print "- Verified $file"
}
# =========================================================

VERSION=$(grep_prop version "${TMPDIR}/module.prop")
ui_print "- Covector version ${VERSION}"

# Disable existing LSPosed installation
LSPOSED_DIR="/data/adb/modules/zygisk_lsposed"
if [ -d "$LSPOSED_DIR" ]; then
    ui_print "*********************************************************"
    ui_print "LSPosed installation detected, disabling it for Covector"
    touch "$LSPOSED_DIR/disable"
    ui_print "*********************************************************"
fi

# 1. This build ships arm64 only
[ "$ARCH" = "arm64" ] && [ "$IS64BIT" = true ] || abort "! Unsupported platform: $ARCH (arm64 only)"
ABI64="arm64-v8a"
ui_print "- Device platform: $ARCH ($ABI64)"

ui_print "- Extracting root module files"
for file in module.prop action.sh service.sh uninstall.sh sepolicy.rule zn_modules.txt framework/covector.dex cli daemon.apk daemon manager.apk; do
    extract "$ZIPFILE" "$file" "$MODPATH"
done

ui_print "- Extracting Zygisk libraries"
mkdir -p "$MODPATH/zygisk"

extract "$ZIPFILE" "lib/$ABI64/libzygisk.so" "$MODPATH/zygisk" true
mv "$MODPATH/zygisk/libzygisk.so" "$MODPATH/zygisk/${ABI64}.so"

ui_print "- Patching binaries for anti-detection"
DEV_PATH=$(tr -dc 'a-z0-9' </dev/urandom | head -c 32)
# One secret per install, shared by the daemon, the Zygisk companion (socket/state paths,
# linker namespace, memfd name, log tag) and the dex2oat wrapper.
[ -f "$MODPATH/zygisk/${ABI64}.so" ] && sed -i "s/5291374ceda0aef7c5d86cd2a4f6a3ac/$DEV_PATH/g" "$MODPATH/zygisk/${ABI64}.so"
[ -f "$MODPATH/daemon.apk" ] && sed -i "s/5291374ceda0aef7c5d86cd2a4f6a3ac/$DEV_PATH/g" "$MODPATH/daemon.apk"
# Shared .gnu_debugdata cache: one decompress per install instead of one per app process. The dir
# is searchable and the cache dir is root-writable only; unprivileged apps can read but not poison it.
printf '%s' "$DEV_PATH" > "$MODPATH/.token"  # service.sh re-labels the cache after restorecon
MISC_CACHE="/data/misc/$DEV_PATH"
mkdir -p "$MISC_CACHE/elf"
printf 'vector\n' > "$MISC_CACHE/.covector"
# chcon is not always on PATH in the installer; KernelSU's set_perm sets owner, mode and context.
set_perm "$MISC_CACHE" 0 0 0711 u:object_r:xposed_data:s0
set_perm "$MISC_CACHE/elf" 0 0 0755 u:object_r:xposed_data:s0
# Remove only earlier Covector installs: token-shaped AND carrying our marker file. A directory that
# merely looks like a token may belong to something else and is never touched.
for p in /data/misc/*; do
  is_our_dir "$p" || continue
  [ "${p##*/}" = "$DEV_PATH" ] || rm -rf "$p"
done
# Per-install state dirs from earlier installs are stale fingerprints; drop them on update.
# The state root is now a bare token under /data/adb; older installs used /data/adb/vector.
STATE_ROOT="/data/adb/$DEV_PATH"
mkdir -p "$STATE_ROOT"
printf 'vector\n' > "$STATE_ROOT/.covector"
for p in /data/adb/*; do
  is_our_dir "$p" || continue
  [ "$p" = "$STATE_ROOT" ] || rm -rf "$p"
done
rm -rf /data/adb/vector 2>/dev/null || true

if [ "$API" -ge 29 ]; then
    ui_print "- Extracting dex2oat binaries"
    mkdir -p "$MODPATH/bin"

    extract "$ZIPFILE" "bin/$ABI64/dex2oat" "$MODPATH/bin" true
    extract "$ZIPFILE" "bin/$ABI64/liboat_hook.so" "$MODPATH/bin" true
    mv "$MODPATH/bin/dex2oat" "$MODPATH/bin/dex2oat64"
    mv "$MODPATH/bin/liboat_hook.so" "$MODPATH/bin/liboat_hook64.so"

    # The dex2oat wrapper is only present on API 29+; its token comes from the same secret.
    [ -f "$MODPATH/bin/dex2oat64" ] && sed -i "s/5291374ceda0aef7c5d86cd2a4f6a3ac/$DEV_PATH/g" "$MODPATH/bin/dex2oat64"
else
    extract "$ZIPFILE" 'system.prop' "$MODPATH"
fi

# Give the root daemon a process name that is unique to this installation.
SHORT_NAME="v$(printf '%s' "$DEV_PATH" | cut -c1-11)"
[ -f "$MODPATH/daemon" ] && sed -i "s/aaaaaaaaaaaa/$SHORT_NAME/" "$MODPATH/daemon"

ui_print "- Setting permissions"
set_perm_recursive "$MODPATH" 0 0 0755 0644
chmod 600 "$MODPATH/.token" 2>/dev/null || true
[ -d "$MODPATH/bin" ] && set_perm_recursive "$MODPATH/bin" 0 2000 0755 0755 u:object_r:xposed_file:s0

set_perm "$MODPATH/daemon" 0 0 0744
set_perm "$MODPATH/cli" 0 0 0744

if [ "$(grep_prop ro.maple.enable)" = "1" ]; then
    ui_print "- Add ro.maple.enable=0"
    echo "ro.maple.enable=0" >>"$MODPATH/system.prop"
fi

ui_print "- Welcome to Covector!"
