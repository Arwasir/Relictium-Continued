package me.jellysquid.mods.sodium.client.render.chunk.data;

/**
 * How much runtime work a section's translucent mesh needs.
 *
 * <p>NONE: the quads are coplanar or there is at most one quad, so the draw order
 * does not matter. STATIC: the quads are parallel and share one order; sorting
 * once at build time is enough. DYNAMIC: multiple normals/orders exist, so the
 * section must be re-sorted as the camera moves.</p>
 */
public enum TranslucencySortLevel {
    NONE,
    STATIC,
    DYNAMIC
}
