/*
 * The mobile network in the bar on top, drawn the way ColorOS does it: the generation over two arrows for data on its way, the first
 * SIM's strength as bars, and the second one's as dots under them. The app's end is Networks.kt.
 */
import GObject from 'gi://GObject';
import Pango from 'gi://Pango';
import PangoCairo from 'gi://PangoCairo';
import St from 'gi://St';

const HEIGHT = 38, LABEL = 15.5, BARS = 43.5;    // what the numbers below are in: the bars, and what stands left of them
const TALL = 14;                                // px, as the icons beside it
const [COLUMN, GAP, DOT] = [7.5, 12, 7.5];
const FAINT = 0.3;

export const Signal = GObject.registerClass(
class VMableSignal extends St.DrawingArea {
    /** [bars]: 0..4 for each SIM; [flow]: 1 data comes in, 2 goes out, 3 both. */
    show_signal(generation, bars, flow) {
        Object.assign(this, {_generation: generation, _bars: bars, _flow: flow, visible: bars.length > 0});
        this.accessible_name = `${generation} ${bars.map(b => `${b}/4`).join(', ')}`.trim();
        this.style = `height: ${TALL}px; width: ${Math.ceil((BARS + (generation ? LABEL : 0)) * TALL / HEIGHT)}px;`;
        this.queue_repaint();
    }

    vfunc_repaint() {
        const cr = this.get_context(), [w, h] = this.get_surface_size();
        const {red, green, blue} = this.get_theme_node().get_foreground_color();
        const ink = lit => cr.setSourceRGBA(red / 255, green / 255, blue / 255, lit ? 1 : FAINT);
        const left = this._generation ? LABEL : 0, wide = left + BARS;
        const scale = Math.min(w / wide, h / HEIGHT);
        cr.translate((w - wide * scale) / 2, (h - HEIGHT * scale) / 2);
        cr.scale(scale, scale);

        const two = this._bars.length > 1, bottom = two ? 28 : HEIGHT;
        for (let i = 0; i < 4; i++) {
            const x = left + i * GAP, tall = DOT + i * (bottom - DOT - 2) / 3;
            ink(i < this._bars[0]);
            pill(cr, x, bottom - tall, COLUMN, tall);
            if (!two) continue;
            ink(i < this._bars[1]);
            pill(cr, x, HEIGHT - DOT, COLUMN, DOT);
        }

        if (this._generation) {
            cr.setLineWidth(3.2);
            cr.setLineCap(1);       // round
            cr.setLineJoin(1);
            for (const [bit, tip, foot] of [[2, 24, 28], [1, 36, 32]]) {
                ink(this._flow & bit);
                cr.moveTo(1.6, foot); cr.lineTo(5.6, tip); cr.lineTo(9.6, foot);
                cr.stroke();
            }
            const text = PangoCairo.create_layout(cr);
            text.set_font_description(Pango.FontDescription.from_string('Sans Bold 20'));
            text.set_text(this._generation, -1);
            const [box] = text.get_pixel_extents();
            const [high, broad] = [16 / box.height, (this._generation.length > 2 ? 29 : 23) / box.width];
            cr.scale(Math.min(broad, high), high);
            cr.translate(-box.x, -box.y);
            ink(true);
            PangoCairo.layout_path(cr, text);        // as a shape: letters drawn as text get coloured edges
            cr.fill();
        }
        cr.$dispose();
    }
});

function pill(cr, x, y, w, h) {
    const r = Math.min(w, h) * 0.45;
    cr.newSubPath();
    cr.arc(x + w - r, y + r, r, -Math.PI / 2, 0);
    cr.arc(x + w - r, y + h - r, r, 0, Math.PI / 2);
    cr.arc(x + r, y + h - r, r, Math.PI / 2, Math.PI);
    cr.arc(x + r, y + r, r, Math.PI, 1.5 * Math.PI);
    cr.closePath();
    cr.fill();
}
