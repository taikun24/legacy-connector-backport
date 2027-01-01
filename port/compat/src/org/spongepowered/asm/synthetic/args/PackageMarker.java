package org.spongepowered.asm.synthetic.args;

// ModLauncher 10 only invokes Mixin's generator for packages owned by the game layer. The mixins of legacy mods with @ModifyArgs need it (Hodgepodge,
// Angelica, GraviSuiteNeo and GuideNH of GT New Horizons). Java refuses a second mod with a class in this package: the game then stops at the start with
// a ResolutionException that names both.
final class PackageMarker {
    private PackageMarker() {}
}
