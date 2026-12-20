# Extract the directory path and change directory 
MODDIR="${0%/*}"
cd "$MODDIR" || exit 1

# restorecon re-labels /data/misc/<token> at boot, which makes zygote unable to write the shared
# ELF debug cache. Re-apply the label, retrying while early boot services settle.
TOKEN=$(cat "$MODDIR/.token" 2>/dev/null)
case "$TOKEN" in (*[!a-z0-9]*|'') TOKEN= ;; esac
[ "${#TOKEN}" -eq 32 ] || TOKEN=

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

if [ -n "$TOKEN" ]; then
  (
    # A secondary state dir can appear after the installer's cleanup; remove stale ones once.
    for p in /data/adb/*; do
      is_our_dir "$p" || continue
      [ "$p" = "/data/adb/$TOKEN" ] || rm -rf "$p"
    done

    # restorecon may reset the cache label at boot. Retry only while it is actually wrong.
    CHCON=$(command -v chcon || echo /system/bin/chcon)
    i=0
    while [ "$i" -lt 24 ]; do
      ls -Zd "/data/misc/$TOKEN/elf" 2>/dev/null | grep -q xposed_data && break
      [ -x "$CHCON" ] && "$CHCON" -R u:object_r:xposed_data:s0 "/data/misc/$TOKEN" 2>/dev/null
      sleep 5
      i=$((i + 1))
    done

    # KernelSU SusFS hides these from unmounted app processes (uid >= 10000); our root/daemon
    # processes keep full access. Re-add every boot because the kernel table is not persisted.
    if [ -x /data/adb/ksud ] && \
       /data/adb/ksud susfs show enabled_features 2>/dev/null | grep -q SUS_PATH; then
      /data/adb/ksud susfs add_sus_path "/data/adb/$TOKEN" 2>/dev/null || true
      /data/adb/ksud susfs add_sus_path "/data/misc/$TOKEN" 2>/dev/null || true
    fi
  ) &
fi

# A root manager runs this script with its own busybox, but a manual bootstrap has nothing in
# front of it except Android's utilities, so this is written for toybox's unshare: it makes a
# mount namespace with -m and takes no propagation flag. The namespace therefore marks its own
# root slave before handing over, which is what keeps the daemon's dex2oat bind-mounts out of
# the global one.
unshare -m /system/bin/sh -c '
    mount -o rslave none / || echo "covector: this mount namespace stays shared" >&2
    exec "$0" "$@"
' "$MODDIR/daemon" "$@" &
