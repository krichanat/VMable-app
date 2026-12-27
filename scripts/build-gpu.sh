#!/usr/bin/env bash
# Host GPU stack for virtio-gpu 3D on Android (aarch64): libepoxy (EGL/GLES dispatch via the
# system libEGL/libGLESv2) and virglrenderer with Venus (Vulkan via the system libvulkan, dlopen'ed).
# QEMU supplies the GL contexts (virgl callbacks), so no gbm/DRM is needed.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd); TP=$ROOT/third_party; SRC=$TP/src; P=$TP/prefix
# no python3-venv/ensurepip on the host: system python + the venv's packages (the venv's own
# scripts keep the path it was made at)
export PYTHONPATH=$ROOT/tools/venv/lib/python3.14/site-packages
meson() { python3 -m mesonbuild.mesonmain "$@"; }
CROSS=$TP/android-aarch64.cross
B=$TP/build; mkdir -p $B

if [ ! -f $B/.epoxy.done ]; then
  rm -rf $B/epoxy
  meson setup $B/epoxy $SRC/libepoxy-1.5.10 --cross-file $CROSS --prefix=$P --libdir=lib \
    --default-library=static --buildtype=release -Degl=yes -Dglx=no -Dx11=false -Dtests=false -Ddocs=false
  meson compile -C $B/epoxy && meson install -C $B/epoxy && touch $B/.epoxy.done
fi

# VMable patch (GLES hosts: hide dual-source blending, see the patch) applied once to the tree
if ! grep -q "VMable: on GLES hosts" $SRC/virglrenderer-1.2.0/src/vrend/vrend_renderer.c; then
  (cd $SRC/virglrenderer-1.2.0 && patch -p1 < $ROOT/patches/virglrenderer-1.2.0-vmable.patch)
fi
if [ ! -f $B/.virgl.done ] || [ "${REBUILD_VIRGL:-0}" = 1 ]; then
  rm -rf $B/virgl
  meson setup $B/virgl $SRC/virglrenderer-1.2.0 --cross-file $CROSS --prefix=$P --libdir=lib \
    --default-library=static --buildtype=release -Dplatforms=auto -Dvenus=true -Dvulkan-dload=true \
    -Drender-server-worker=thread -Dcheck-gl-errors=false -Dtests=false -Dvideo=false \
    -Dc_args="-I$TP/android-compat" -Dc_link_args="-llog"
  meson compile -C $B/virgl && meson install -C $B/virgl && touch $B/.virgl.done
fi
sed -i "s|^Libs: -L\${libdir} -lvirglrenderer -lm -pthread|Libs: -L\${libdir} -lvirglrenderer -lepoxy -llog -ldl -lm -pthread|" $P/lib/pkgconfig/virglrenderer.pc
ls -la $P/lib/libepoxy.a $P/lib/libvirglrenderer.a $P/libexec/virgl_render_server 2>/dev/null || true
