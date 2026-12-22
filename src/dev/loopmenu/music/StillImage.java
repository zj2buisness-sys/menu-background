package dev.loopmenu.music;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageInputStreamImpl;

/** A PNG or JPEG, turned as its camera says, on black. */
final class StillImage implements FrameSource {
    /** More pixels than this are not read, but only every second or third one. */
    private static final long MAX_READ = 16_000_000;
    /** Normal files have about 10. Each one costs as much time as a whole picture. */
    private static final int MAX_SCANS = 100;
    private static final int[] PNG = {0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    private final int width;
    private final int height;
    private final int[] pixels;

    private StillImage(int width, int height, int[] pixels) {
        this.width = width;
        this.height = height;
        this.pixels = pixels;
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public boolean animated() {
        return false;
    }

    @Override
    public int next(int[] argb) {
        System.arraycopy(pixels, 0, argb, 0, pixels.length);
        return 100;
    }

    @Override
    public void close() {
    }

    /** What the start of the file says. Orientation is the EXIF number, 1 to 8. */
    private record Header(boolean png, int width, int height, int orientation) {
        boolean sideways() {
            return orientation > 4;
        }
    }

    static WallpaperSources.Info probe(GifInput in, boolean png) throws IOException {
        Header header = png ? pngHeader(in) : jpegHeader(in);
        return header.sideways() ? new WallpaperSources.Info(header.height, header.width, 1, 0)
                : new WallpaperSources.Info(header.width, header.height, 1, 0);
    }

    static StillImage open(GifInput in, boolean png) throws IOException {
        Header header = png ? pngHeader(in) : jpegHeader(in);
        int[] size = header.sideways() ? StillScaler.fit(header.height, header.width)
                : StillScaler.fit(header.width, header.height);
        int w = header.sideways() ? size[1] : size[0]; // before turning
        int h = header.sideways() ? size[0] : size[1];

        BufferedImage image;
        try {
            image = read(new Stream(in, 0, null), header);
        } catch (IOException | RuntimeException e) {
            if (png) {
                throw new IOException("This PNG picture is damaged or of a kind that cannot be shown.", e);
            }
            try { // Java is picky about the extras in a JPEG: try without them
                in.seek(0);
                byte[] start = plainJpegStart(in);
                image = read(new Stream(in, in.position(), start), header);
            } catch (IOException | RuntimeException again) {
                throw new IOException("This JPEG picture is damaged or of a kind that cannot be shown.", again);
            }
        }
        StillScaler.Rows rows = rows(image);
        int[] pixels = new int[w * h];
        if (image.getWidth() == w && image.getHeight() == h) {
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                rows.read(y, row);
                System.arraycopy(row, 0, pixels, y * w, w);
            }
        } else {
            int iw = image.getWidth();
            int ih = image.getHeight();
            new StillScaler(0, 0, iw, ih, iw, ih, w, h).scale(rows, pixels, 0, ih);
        }
        return new StillImage(size[0], size[1], turn(pixels, w, h, header.orientation));
    }

    private static BufferedImage read(ImageInputStream stream, Header header) throws IOException {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(header.png ? "png" : "jpeg");
        if (!readers.hasNext()) {
            throw new IOException("Java cannot read such pictures here.");
        }
        ImageReader reader = readers.next();
        try (stream) {
            reader.setInput(stream, true, true);
            WallpaperSources.checkSize(reader.getWidth(0), reader.getHeight(0));
            ImageReadParam param = reader.getDefaultReadParam();
            int step = 1;
            while ((long) (header.width / step) * (header.height / step) > MAX_READ) {
                step++;
            }
            param.setSourceSubsampling(step, step, 0, 0);
            // a photo with its own color profile is converted while it is read
            for (Iterator<ImageTypeSpecifier> types = reader.getImageTypes(0); types.hasNext(); ) {
                ImageTypeSpecifier type = types.next();
                if (type.getColorModel().getColorSpace().isCS_sRGB()) {
                    param.setDestinationType(type);
                    break;
                }
                if (type.getNumBands() < 3) {
                    break;
                }
            }
            return reader.read(0, param);
        } finally {
            reader.dispose();
        }
    }

    /** The rows of an image as opaque colors: what is transparent gets darker, down to black. */
    private static StillScaler.Rows rows(BufferedImage image) {
        int w = image.getWidth();
        ColorModel model = image.getColorModel();
        Raster raster = image.getRaster();
        int bands = raster.getNumBands();
        boolean gray = model.getColorSpace().getType() == ColorSpace.TYPE_GRAY;
        int type = raster.getTransferType();
        // Java would brighten gray pictures, and is slow with 16 bits
        if (model instanceof ComponentColorModel && (gray || model.getColorSpace().isCS_sRGB())
                && (type == DataBuffer.TYPE_BYTE || type == DataBuffer.TYPE_USHORT) && !model.isAlphaPremultiplied()) {
            int[] samples = new int[w * bands];
            int down = type == DataBuffer.TYPE_BYTE ? 0 : 8;
            boolean alpha = model.hasAlpha();
            return (y, into) -> {
                raster.getPixels(0, y, w, 1, samples);
                for (int x = 0, p = 0; x < w; x++, p += bands) {
                    int r = samples[p] >> down;
                    int g = gray ? r : samples[p + 1] >> down;
                    int b = gray ? r : samples[p + 2] >> down;
                    into[x] = onBlack((alpha ? samples[p + bands - 1] >> down : 255) << 24 | r << 16 | g << 8 | b);
                }
            };
        }
        return (y, into) -> {
            image.getRGB(0, y, w, 1, into, 0, w);
            for (int x = 0; x < w; x++) {
                into[x] = onBlack(into[x]);
            }
        };
    }

    private static int onBlack(int argb) {
        int a = argb >>> 24;
        if (a == 255) {
            return argb;
        }
        return 0xFF000000 | ((argb >> 16 & 0xFF) * a + 127) / 255 << 16 | ((argb >> 8 & 0xFF) * a + 127) / 255 << 8
                | ((argb & 0xFF) * a + 127) / 255;
    }

    private static int[] turn(int[] from, int w, int h, int orientation) {
        if (orientation == 1) {
            return from;
        }
        int[] to = new int[from.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int at = switch (orientation) {
                    case 2 -> y * w + (w - 1 - x);
                    case 3 -> (h - 1 - y) * w + (w - 1 - x);
                    case 4 -> (h - 1 - y) * w + x;
                    case 5 -> x * h + y;
                    case 6 -> x * h + (h - 1 - y);
                    case 7 -> (w - 1 - x) * h + (h - 1 - y);
                    default -> (w - 1 - x) * h + y;
                };
                to[at] = from[y * w + x];
            }
        }
        return to;
    }

    private static Header pngHeader(GifInput in) throws IOException {
        for (int expected : PNG) {
            if (in.read() != expected) {
                throw new IOException("This PNG picture is damaged.");
            }
        }
        in.skip(8);
        int wHigh = in.read16Big();
        int wLow = in.read16Big();
        int hHigh = in.read16Big();
        int hLow = in.read16Big();
        if (hLow < 0) {
            throw new IOException("This PNG picture is cut off.");
        }
        int w = wHigh << 16 | wLow;
        int h = hHigh << 16 | hLow;
        WallpaperSources.checkSize(w, h);
        return new Header(true, w, h, 1);
    }

    /** The next marker of a JPEG; -1 at the end. */
    private static int marker(GifInput in) throws IOException {
        int b = in.read();
        while (b >= 0) {
            if (b != 0xFF) {
                b = in.read();
                continue;
            }
            while (b == 0xFF) {
                b = in.read();
            }
            if (b > 0 && b != 1 && (b < 0xD0 || b > 0xD8)) { // those have no content
                return b;
            }
        }
        return -1;
    }

    private static boolean isSize(int marker) {
        return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
    }

    private static Header jpegHeader(GifInput in) throws IOException {
        int orientation = 1;
        in.seek(2);
        while (true) {
            int marker = marker(in);
            int length = in.read16Big() - 2;
            if (marker < 0 || marker == 0xD9 || marker == 0xDA || length < 0) {
                throw new IOException("This JPEG picture is damaged or cut off.");
            }
            if (isSize(marker)) {
                in.read();
                int h = in.read16Big();
                int w = in.read16Big();
                int parts = in.read();
                if (parts < 0) {
                    throw new IOException("This JPEG picture is cut off.");
                }
                if (parts == 4) {
                    throw new IOException("This JPEG has print colors (CMYK). Save it again as a normal RGB picture.");
                }
                WallpaperSources.checkSize(w, h);
                in.skip(length - 6);
                checkScans(in);
                return new Header(false, w, h, orientation);
            }
            if (marker == 0xE1 && orientation == 1) {
                byte[] segment = new byte[length];
                if (in.read(segment, 0, length) == length) {
                    orientation = orientation(segment);
                }
            } else {
                in.skip(length);
            }
        }
    }

    /** Refuses a picture that is sent in so many steps that decoding would take minutes. */
    private static void checkScans(GifInput in) throws IOException {
        int scans = 0;
        for (int marker = marker(in); marker >= 0 && marker != 0xD9; marker = marker(in)) {
            if (marker == 0xDA && ++scans > MAX_SCANS) {
                throw new IOException("This JPEG picture is too complicated, or the file is damaged. Save it again as a normal JPEG.");
            }
            in.skip(Math.max(0, in.read16Big() - 2));
        }
    }

    /** The orientation in an EXIF segment, or 1. */
    private static int orientation(byte[] exif) {
        if (exif.length < 14 || exif[0] != 'E' || exif[1] != 'x' || exif[2] != 'i' || exif[3] != 'f' || exif[4] != 0) {
            return 1;
        }
        boolean little = exif[6] == 'I';
        long directory = 6 + (number(exif, 10, 4, little) & 0xFFFFFFFFL);
        if (directory + 2 > exif.length) {
            return 1;
        }
        int count = number(exif, (int) directory, 2, little);
        for (int i = 0; i < count; i++) {
            long entry = directory + 2 + i * 12L;
            if (entry + 12 > exif.length) {
                return 1;
            }
            if (number(exif, (int) entry, 2, little) == 0x0112) {
                int type = number(exif, (int) entry + 2, 2, little);
                int value = number(exif, (int) entry + 8, type == 4 ? 4 : 2, little);
                return value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    private static int number(byte[] in, int at, int bytes, boolean little) {
        int value = 0;
        for (int i = 0; i < bytes; i++) {
            value = value << 8 | in[at + (little ? bytes - 1 - i : i)] & 0xFF;
        }
        return value;
    }

    /** The start of a JPEG up to its size, without comments, EXIF, profiles and previews. Leaves the input behind that. */
    private static byte[] plainJpegStart(GifInput in) throws IOException {
        ByteArrayOutputStream start = new ByteArrayOutputStream();
        start.write(0xFF);
        start.write(0xD8);
        in.skip(2);
        while (true) {
            int marker = marker(in);
            int length = in.read16Big();
            if (marker < 0 || length < 2) {
                throw new IOException("cut off");
            }
            if (marker >= 0xE0 && marker <= 0xFE && marker != 0xEE) {
                in.skip(length - 2);
                continue;
            }
            byte[] segment = new byte[length - 2];
            int got = in.read(segment, 0, segment.length);
            start.write(0xFF);
            start.write(marker);
            start.write(length >> 8);
            start.write(length);
            start.write(segment, 0, got);
            if (isSize(marker) || start.size() > 1 << 20) {
                return start.toByteArray();
            }
        }
    }

    /** Our input for ImageIO, without its cache files: some bytes, then the file from a position on. */
    private static final class Stream extends ImageInputStreamImpl {
        private final GifInput in;
        private final long from;
        private final byte[] start;

        Stream(GifInput in, long from, byte[] start) {
            this.in = in;
            this.from = from;
            this.start = start == null ? new byte[0] : start;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] into, int offset, int count) throws IOException {
            checkClosed();
            bitOffset = 0;
            if (count == 0) {
                return 0;
            }
            int n;
            if (streamPos < start.length) {
                n = new ByteArrayInputStream(start, (int) streamPos, start.length).read(into, offset, count);
            } else {
                in.seek(from + streamPos - start.length);
                n = in.read(into, offset, count);
            }
            if (n <= 0) {
                return -1;
            }
            streamPos += n;
            return n;
        }
    }
}
