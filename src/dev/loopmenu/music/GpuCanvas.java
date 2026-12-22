package dev.loopmenu.music;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/** Draws with Minecraft's own textures. */
final class GpuCanvas implements Canvas {
    /** Blits take whole texels; pretending every texture is this large gives cropping without rounding. */
    private static final int UNITS = 65536;
    private static final AtomicLong IDS = new AtomicLong();

    @Override
    public Surface create(int width, int height) {
        return new Texture(width, height);
    }

    @Override
    public void fill(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int argb) {
        g.fill(x0, y0, x1, y1, argb);
    }

    @Override
    public void later(Runnable task) {
        // schedule() always queues, unlike execute(), which runs at once on this thread. The queue is emptied
        // before the next frame is put together, so after this frame has been drawn.
        Minecraft.getInstance().schedule(task);
    }

    @Override
    public int guiScale() {
        return Minecraft.getInstance().getWindow().getGuiScale();
    }

    @Override
    public long nanos() {
        return System.nanoTime();
    }

    /** Smooth when scaled, and the border never picks up colour from the opposite side. */
    private static final class Smooth extends DynamicTexture {
        Smooth(String label, NativeImage image) {
            super(() -> label, image);
        }

        void smooth() {
            sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        }
    }

    private static final class Texture implements Surface {
        private final Identifier id;
        private final int width;
        private final int height;
        private Smooth texture;

        Texture(int width, int height) {
            this.width = width;
            this.height = height;
            id = Identifier.fromNamespaceAndPath("loopmenumusic", "dynamic/" + IDS.incrementAndGet());
            NativeImage image = new NativeImage(width, height, true);
            Smooth made = null;
            try {
                made = new Smooth(id.toString(), image);
                made.smooth();
                Minecraft.getInstance().getTextureManager().register(id, made);
                texture = made;
            } catch (Throwable t) {
                if (made != null) {
                    made.close();
                } else {
                    image.close();
                }
                throw t;
            }
        }

        @Override
        public void upload(int[] abgr) {
            write(texture.getPixels(), abgr, width, height);
            texture.upload();
        }

        @Override
        public void blit(GuiGraphicsExtractor g, Fit.Area a, int tint) {
            g.blit(RenderPipelines.GUI_TEXTURED, id, a.x(), a.y(), a.u0() * UNITS, a.v0() * UNITS, a.width(),
                    a.height(), Math.round((a.u1() - a.u0()) * UNITS), Math.round((a.v1() - a.v0()) * UNITS),
                    UNITS, UNITS, tint);
        }

        @Override
        public void close() {
            if (texture != null) {
                texture = null;
                // Also closes the texture and its pixels.
                Minecraft.getInstance().getTextureManager().release(id);
            }
        }
    }

    /** One bulk copy; the slow way only if the buffer is not what it is expected to be. */
    static void write(NativeImage image, int[] abgr, int width, int height) {
        int count = width * height;
        ByteBuffer bytes = image.getPixelBytes();
        if (bytes != null && bytes.remaining() == count * 4L && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
            bytes.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(abgr, 0, count);
            return;
        }
        for (int y = 0, i = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setPixelABGR(x, y, abgr[i++]);
            }
        }
    }
}
