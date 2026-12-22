package dev.loopmenu.music;

/** How a wallpaper fills the window. */
enum Fit {
    /** Covers the window; what sticks out is cropped evenly on both sides. */
    FILL,
    /** The whole picture, centred, with black bars where it does not reach. */
    FIT,
    /** The whole picture, pulled to the shape of the window. */
    STRETCH;

    /** A rectangle in GUI units and the part of the picture (0..1) shown in it. */
    record Area(int x, int y, int width, int height, float u0, float v0, float u1, float v1) {
    }

    /** Where a picture goes in a window. GUI units are square at every GUI scale, so only the shapes matter. */
    Area place(int windowW, int windowH, int imageW, int imageH) {
        int ww = Math.max(1, windowW);
        int wh = Math.max(1, windowH);
        double iw = Math.max(1, imageW);
        double ih = Math.max(1, imageH);
        if (this == STRETCH) {
            return new Area(0, 0, ww, wh, 0, 0, 1, 1);
        }
        if (this == FILL) {
            return crop(0, 0, ww, wh, iw, ih);
        }
        double scale = Math.min(ww / iw, wh / ih);
        double exactW = iw * scale;
        double exactH = ih * scale;
        int w = Math.clamp(Math.round(exactW), 1, ww);
        int h = Math.clamp(Math.round(exactH), 1, wh);
        int x = (ww - w) / 2;
        int y = (wh - h) / 2;
        // Rounding to whole units would bend the picture slightly; trimming under half a unit keeps its shape.
        return exactW < 8 || exactH < 8 ? new Area(x, y, w, h, 0, 0, 1, 1) : crop(x, y, w, h, iw, ih);
    }

    private static Area crop(int x, int y, int w, int h, double iw, double ih) {
        double scale = Math.max(w / iw, h / ih);
        double cutU = Math.max(0, (1 - w / (iw * scale)) / 2);
        double cutV = Math.max(0, (1 - h / (ih * scale)) / 2);
        return new Area(x, y, w, h, (float) cutU, (float) cutV, (float) (1 - cutU), (float) (1 - cutV));
    }
}
