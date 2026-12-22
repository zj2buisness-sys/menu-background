package dev.loopmenu.music;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Opens wallpapers and reads their size. The content of a file decides its type, not the name. */
final class WallpaperSources {
    static final int MAX_SIDE = 8192;
    static final int MAX_PIXELS = 40_000_000;
    static final int MAX_GIF_PIXELS = 16_000_000; // these stay in memory while the GIF plays

    /** The size of the file's picture (it may be shown smaller). A picture that does not move has 1 frame and 0 seconds. */
    record Info(int width, int height, int frames, double seconds) {
    }

    private enum Type { GIF, PNG, JPEG }

    private WallpaperSources() {
    }

    /** Endless frames. The message of the exception can be shown to the player. */
    static FrameSource open(Wallpaper wallpaper) throws IOException {
        FrameSource source = openPlain(wallpaper);
        int times = Math.min(StillScaler.MAX_WIDTH / source.width(), StillScaler.MAX_HEIGHT / source.height());
        if (!wallpaper.id().startsWith("builtin:") || times < 2) {
            return source;
        }
        try {
            return new Guarded(new Enlarged(source, times, new int[source.width() * source.height()]));
        } catch (OutOfMemoryError e) {
            source.close();
            throw new IOException("There is not enough memory to show this wallpaper.", e);
        }
    }

    private static FrameSource openPlain(Wallpaper wallpaper) throws IOException {
        return guard(() -> {
            GifInput in = input(wallpaper);
            try {
                Type type = type(in);
                if (type == Type.GIF) {
                    return new Guarded(new GifSource(in));
                }
                FrameSource still = StillImage.open(in, type == Type.PNG);
                in.close();
                return new Guarded(still);
            } catch (Throwable e) {
                in.close();
                throw e;
            }
        });
    }

    /** Size, frames and length, without decoding pixels. Fails for files that open() would not take. */
    static Info probe(Path path) throws IOException {
        return guard(() -> {
            try (GifInput in = file(path)) {
                Type type = type(in);
                return type == Type.GIF ? GifSource.probe(in) : StillImage.probe(in, type == Type.PNG);
            }
        });
    }

    /** The first frame, cut to the shape tw x th. */
    static int[] thumbnail(Wallpaper wallpaper, int tw, int th) throws IOException {
        return guard(() -> {
            checkSize(tw, th);
            try (FrameSource source = openPlain(wallpaper)) {
                int w = source.width();
                int h = source.height();
                int[] frame = new int[w * h];
                source.next(frame);
                double scale = Math.min((double) w / tw, (double) h / th);
                double cw = tw * scale;
                double ch = th * scale;
                int[] small = new int[tw * th];
                new StillScaler((w - cw) / 2, (h - ch) / 2, cw, ch, w, h, tw, th)
                        .scale((row, into) -> System.arraycopy(frame, row * w, into, 0, w), small, 0, h);
                return small;
            }
        });
    }

    static void checkSize(int width, int height) throws IOException {
        checkSize(width, height, MAX_PIXELS);
    }

    static void checkSize(int width, int height, int maxPixels) throws IOException {
        if (width == 0 || height == 0) {
            throw new IOException("This picture is empty: its size is " + width + " x " + height + ".");
        }
        if (width < 0 || height < 0 || width > MAX_SIDE || height > MAX_SIDE || (long) width * height > maxPixels) {
            throw new IOException("This picture is too large, or the file is damaged. It may have up to " + MAX_SIDE
                    + " pixels per side and " + maxPixels / 1_000_000 + " megapixels.");
        }
    }

    private static GifInput input(Wallpaper wallpaper) throws IOException {
        if (wallpaper.file() != null) {
            return file(wallpaper.file());
        }
        String id = wallpaper.id();
        if (!id.matches("builtin:[a-z0-9_-]+")) {
            throw new IOException("There is no wallpaper to show.");
        }
        try (InputStream stream = BuiltInArt.open(id.substring(8))) {
            if (stream == null) {
                throw new IOException("This wallpaper is missing from the mod.");
            }
            return new GifInput(stream.readAllBytes());
        }
    }

    private static GifInput file(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            throw new IOException("This is a folder, not a picture.");
        }
        return new GifInput(path);
    }

    /** Leaves the input at its start. Files that are something else get a message that names it. */
    private static Type type(GifInput in) throws IOException {
        byte[] bytes = new byte[256];
        int n = in.read(bytes, 0, bytes.length);
        in.seek(0);
        if (n == 0) {
            throw new IOException("This file is empty.");
        }
        String start = new String(bytes, 0, n, StandardCharsets.ISO_8859_1);
        if (start.startsWith("GIF8")) {
            return Type.GIF;
        }
        if (start.startsWith("\u0089PNG")) {
            return Type.PNG;
        }
        if (start.startsWith("\u00FF\u00D8\u00FF")) {
            return Type.JPEG;
        }
        String text = (start.startsWith("\u00EF\u00BB\u00BF") ? start.substring(3) : start).strip();
        if (text.startsWith("<") && !text.contains("<svg")) {
            throw new IOException("This is a web page, not a picture. Download the picture itself.");
        }
        String other = other(start);
        if (other == null) {
            throw new IOException("This is not a GIF, PNG or JPG picture.");
        }
        throw new IOException("This is really " + other + ". Convert it to a GIF and add that instead.");
    }

    private static String other(String start) {
        if (start.startsWith("RIFF")) {
            return start.startsWith("WEBP", 8) ? "a WebP picture" : start.startsWith("AVI ", 8) ? "an AVI video" : null;
        }
        if (start.startsWith("ftyp", 4)) {
            // the main brand, then a version, then more brands
            int end = Math.min(start.length(), Math.max(12, start.charAt(2) << 8 | start.charAt(3)));
            String brands = start.substring(8, Math.max(8, end));
            if (brands.contains("avif") || brands.contains("avis")) {
                return "an AVIF picture";
            }
            if (brands.startsWith("hei") || brands.startsWith("hev") || brands.startsWith("mif1")
                    || brands.startsWith("msf1")) {
                return "a HEIC picture";
            }
            return brands.startsWith("qt") ? "a MOV video" : "an MP4 video";
        }
        if (start.startsWith("\u001AE\u00DF\u00A3")) {
            return start.contains("webm") ? "a WebM video" : "an MKV video";
        }
        if (start.startsWith("BM")) {
            return "a BMP picture";
        }
        if (start.startsWith("II*\0") || start.startsWith("MM\0*")) {
            return "a TIFF picture";
        }
        if (start.startsWith("8BPS")) {
            return "a Photoshop file";
        }
        if (start.startsWith("\u00FF\n") || start.startsWith("JXL ", 4)) {
            return "a JPEG XL picture";
        }
        return start.contains("<svg") ? "an SVG picture" : null;
    }

    /** Pixel art, each pixel as a square of the same size, so that it stays crisp. */
    private record Enlarged(FrameSource source, int times, int[] small) implements FrameSource {
        @Override
        public int width() {
            return source.width() * times;
        }

        @Override
        public int height() {
            return source.height() * times;
        }

        @Override
        public boolean animated() {
            return source.animated();
        }

        @Override
        public int next(int[] argb) throws IOException {
            int millis = source.next(small);
            int w = source.width();
            int wide = w * times;
            for (int y = 0, to = 0; y < source.height(); y++) {
                int row = to;
                for (int x = 0; x < w; x++) {
                    int color = small[y * w + x];
                    for (int i = 0; i < times; i++) {
                        argb[to++] = color;
                    }
                }
                for (int i = 1; i < times; i++, to += wide) {
                    System.arraycopy(argb, row, argb, to, wide);
                }
            }
            return millis;
        }

        @Override
        public void close() {
            source.close();
        }
    }

    /** Lets nothing but an IOException out. */
    private record Guarded(FrameSource source) implements FrameSource {
        @Override
        public int width() {
            return source.width();
        }

        @Override
        public int height() {
            return source.height();
        }

        @Override
        public boolean animated() {
            return source.animated();
        }

        @Override
        public int next(int[] argb) throws IOException {
            return guard(() -> source.next(argb));
        }

        @Override
        public void close() {
            source.close();
        }
    }

    private interface Work<T> {
        T run() throws IOException;
    }

    private static <T> T guard(Work<T> work) throws IOException {
        try {
            return work.run();
        } catch (NoSuchFileException e) {
            throw new IOException("This wallpaper file is gone.", e);
        } catch (AccessDeniedException e) {
            throw new IOException("This wallpaper file may not be read.", e);
        } catch (FileSystemException e) {
            throw new IOException("This wallpaper file cannot be read.", e);
        } catch (ClosedChannelException e) {
            throw new IOException("This wallpaper is closed.", e);
        } catch (IOException e) {
            throw e;
        } catch (OutOfMemoryError e) {
            throw new IOException("There is not enough memory to show this wallpaper.", e);
        } catch (RuntimeException | Error e) {
            throw new IOException("This wallpaper file is damaged.", e);
        }
    }
}
