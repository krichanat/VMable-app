// Fingers and a pointer for nest.sh (Shell.Eval). Every call returns at once; the steps run on their own clock.
// T.busy tells whether they are still going on.
//   T.play([['down',0,x,y],['move',0,x,y],['up',0],['abs',x,y],['press',b],['release',b],['wait',ms],['wheel',v120]...])
globalThis.T ??= (() => {
    const {Clutter, GLib} = imports.gi, seat = global.stage.context.get_backend().get_default_seat();
    const touch = seat.create_virtual_device(Clutter.InputDeviceType.TOUCHSCREEN_DEVICE);
    const mouse = seat.create_virtual_device(Clutter.InputDeviceType.POINTER_DEVICE);
    const now = () => GLib.get_monotonic_time();
    const act = {
        down: (s, x, y) => touch.notify_touch_down(now(), s, x, y), move: (s, x, y) => touch.notify_touch_motion(now(), s, x, y), up: s => touch.notify_touch_up(now(), s),
        cancel: s => { GLib.file_set_contents(GLib.getenv('VMABLE_CANCEL'), ''); touch.notify_touch_up(now(), s); },  // needs cancel.c
        abs: (x, y) => mouse.notify_absolute_motion(now(), x, y), press: b => mouse.notify_button(now(), b, 1), release: b => mouse.notify_button(now(), b, 0),
        wheel: v => mouse.notify_discrete_scroll(now(), v > 0 ? Clutter.ScrollDirection.UP : Clutter.ScrollDirection.DOWN, Clutter.ScrollSource.WHEEL),
    };
    return {busy: 0, play(steps) {
        this.busy++;
        const next = () => {
            while (steps.length) {
                const [what, ...a] = steps.shift();
                if (what === 'wait') { GLib.timeout_add(0, a[0], () => { next(); return false; }); return; }
                act[what](...a);
            }
            this.busy--;
        };
        next();
    }};
})();
