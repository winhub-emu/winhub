# Xvfb (X.Org virtual framebuffer server)

Unmodified `usr/bin/Xvfb` from the Arch Linux ARM package
`xorg-server-xvfb-21.1.26-1-aarch64.pkg.tar.xz`
(sha256 `c4729aaf327fae3f19795f4fbcad8035798316d4c812c56953c32796f1cf916c`,
http://mirror.archlinuxarm.org/aarch64/extra/). Licence: see `COPYING` (X.Org / MIT).

Used by the in-app Steam client screen: Valve's Steam refuses to start without an X display, and
the Linux runtime only carries Xwayland (which needs a compositor). Everything Xvfb links against
is already in the runtime (linuxfs r9, glibc 2.43). The app copies it to `/usr/bin/Xvfb` in the
runtime before starting Steam.
