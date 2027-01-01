package dev.modding.legacyconnector.host;

/**
 * In place of Mixin's {@code Args} in this mod's own mixins, whose {@code ModifyArgs} the conversion turns into {@code WrapOperation}: they do without the
 * class Mixin makes while the game runs. The {@code ModifyArgs} of other mods stay, and that class finds its package by
 * {@code org.spongepowered.asm.synthetic.args.PackageMarker}.
 */
public final class Args {
    private final Object[] values;

    public Args(Object... values) {
        this.values = values;
    }

    @SuppressWarnings("unchecked")
    public <T> T get(int index) {
        return (T) values[index];
    }

    public <T> void set(int index, T value) {
        values[index] = value;
    }
}
