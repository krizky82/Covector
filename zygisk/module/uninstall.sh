# Remove this install's token-named state and ELF cache; other installs are left alone.
TOKEN=$(cat /data/adb/modules/zygisk_covector/.token 2>/dev/null)
# A malformed or tampered token must never turn into a broad rm -rf path.
case "$TOKEN" in
  *[!a-z0-9]*|'') TOKEN= ;;
esac
if [ "${#TOKEN}" -eq 32 ]; then
  for d in "/data/adb/$TOKEN" "/data/misc/$TOKEN"; do
    for marker in .covector .vector; do
      [ -f "$d/$marker" ] || continue
      c=$(cat "$d/$marker" 2>/dev/null)
      if [ "$c" = "covector" ] || [ "$c" = "vector" ]; then rm -rf "$d"; break; fi
    done
  done
fi
