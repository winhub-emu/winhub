#!/usr/bin/env python3
# Prints a list entry for the Steam build Valve currently offers: the names, sizes and checksums of
# the packages the in-app Steam screen uses. Add it to steam-client.json in the catalog and to
# app/src/main/assets/steamclient/pin.json only after that build was tested on a device.
# usage: pin.py <glue level>
import json, re, sys, urllib.request
WANTED = ["bins_linuxarm64_linuxarm64", "sdl3_linuxarm64_linuxarm64", "codecs_linuxarm64_linuxarm64",
          "resource_linuxarm64_linuxarm64", "steamui_websrc_all", "steamui_websrc_sounds_all",
          "steamui_websrc_movies_all", "public_all", "resources_all", "resources_hidpi_all",
          "resources_misc_all", "strings_all", "strings_en_all", "bins_hardware_all", "tenfoot_images_all"]
text = urllib.request.urlopen("https://client-update.fastly.steamstatic.com/steam_client_publicbeta_linuxarm64", timeout=30).read().decode()
version = re.search(r'"version"\s+"(\d+)"', text).group(1)
blocks = {m.group(1): dict(re.findall(r'"([^"]+)"\s+"([^"]*)"', m.group(2))) for m in re.finditer(r'^\t"([^"]+)"\s*\n\t\{(.*?)\n\t\}', text, re.S | re.M)}
parts = []
for name in WANTED:
    b = blocks[name]
    vz = b.get("zipvz", "")
    parts.append({"name": name, "file": b["file"], "sha2": b["sha2"], "zipvz": vz, "sha2vz": b.get("sha2vz", ""),
                  "size": int(vz.rsplit("_", 1)[1]) if vz else int(b["size"])})
print(json.dumps({"pins": [{"glue": int(sys.argv[1]), "version": version, "parts": parts}]}, indent=1))
