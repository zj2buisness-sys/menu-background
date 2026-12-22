package dev.loopmenu.music;

import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** Slider that snaps to fixed steps; saves when the mouse is released. */
final class StepSlider extends AbstractSliderButton {
    private final double min;
    private final double max;
    private final double step;
    private final DoubleConsumer onChange;
    private final DoubleFunction<Component> label;

    StepSlider(double min, double max, double step, double now, DoubleConsumer onChange, DoubleFunction<Component> label) {
        super(0, 0, 200, 20, label.apply(now), (now - min) / (max - min));
        this.min = min;
        this.max = max;
        this.step = step;
        this.onChange = onChange;
        this.label = label;
    }

    /** Shows a value that was set elsewhere. */
    void show(double now) {
        value = Math.clamp((now - min) / (max - min), 0.0, 1.0);
        updateMessage();
    }

    private double current() {
        return min + Math.round(value * (max - min) / step) * step;
    }

    @Override
    protected void updateMessage() {
        setMessage(label.apply(current()));
    }

    @Override
    protected void applyValue() {
        double v = current();
        value = Math.clamp((v - min) / (max - min), 0.0, 1.0);
        onChange.accept(v);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        // Vanilla moves one pixel per press, which the snapping would undo.
        if (canChangeValue && (event.isLeft() || event.isRight())) {
            double d = step / (max - min);
            setValue(value + (event.isLeft() ? -d : d));
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onRelease(MouseButtonEvent event) {
        super.onRelease(event);
        MenuMusicClient.save();
    }
}
