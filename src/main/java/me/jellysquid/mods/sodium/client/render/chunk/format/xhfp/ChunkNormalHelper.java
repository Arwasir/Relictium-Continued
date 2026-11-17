package me.jellysquid.mods.sodium.client.render.chunk.format.xhfp;

/**
 * Face-normal and tangent computation for the extended terrain format.
 *
 * <p>Same algorithm and packing as the Iris reference implementation: the normal is packed into
 * four signed bytes (the fourth is zero here), and the tangent is derived from the first triangle
 * of the quad, with its handedness in {@code w}.</p>
 */
public final class ChunkNormalHelper {
    private ChunkNormalHelper() {
    }

    /**
     * Computes the face normal of the quad and returns it packed as four signed bytes.
     */
    public static int computeFaceNormal(ChunkQuadView quad) {
        final float dx0 = quad.x(2) - quad.x(0);
        final float dy0 = quad.y(2) - quad.y(0);
        final float dz0 = quad.z(2) - quad.z(0);
        final float dx1 = quad.x(3) - quad.x(1);
        final float dy1 = quad.y(3) - quad.y(1);
        final float dz1 = quad.z(3) - quad.z(1);

        float normX = dy0 * dz1 - dz0 * dy1;
        float normY = dz0 * dx1 - dx0 * dz1;
        float normZ = dx0 * dy1 - dy0 * dx1;

        float length = (float) Math.sqrt(normX * normX + normY * normY + normZ * normZ);

        if (length != 0.0f) {
            normX /= length;
            normY /= length;
            normZ /= length;
        }

        return packNormal(normX, normY, normZ, 0.0f);
    }

    /**
     * Computes the tangent of the first triangle of the quad, given the packed face normal.
     */
    public static int computeTangent(ChunkQuadView quad, int packedNormal) {
        final float normalX = getPackedNormalComponent(packedNormal, 0);
        final float normalY = getPackedNormalComponent(packedNormal, 1);
        final float normalZ = getPackedNormalComponent(packedNormal, 2);

        final float x0 = quad.x(0);
        final float y0 = quad.y(0);
        final float z0 = quad.z(0);

        final float x1 = quad.x(1);
        final float y1 = quad.y(1);
        final float z1 = quad.z(1);

        final float x2 = quad.x(2);
        final float y2 = quad.y(2);
        final float z2 = quad.z(2);

        final float edge1x = x1 - x0;
        final float edge1y = y1 - y0;
        final float edge1z = z1 - z0;

        final float edge2x = x2 - x0;
        final float edge2y = y2 - y0;
        final float edge2z = z2 - z0;

        final float u0 = quad.u(0);
        final float v0 = quad.v(0);

        final float u1 = quad.u(1);
        final float v1 = quad.v(1);

        final float u2 = quad.u(2);
        final float v2 = quad.v(2);

        final float deltaU1 = u1 - u0;
        final float deltaV1 = v1 - v0;
        final float deltaU2 = u2 - u0;
        final float deltaV2 = v2 - v0;

        final float denominator = deltaU1 * deltaV2 - deltaU2 * deltaV1;
        final float f = denominator == 0.0f ? 1.0f : 1.0f / denominator;

        float tangentX = f * (deltaV2 * edge1x - deltaV1 * edge2x);
        float tangentY = f * (deltaV2 * edge1y - deltaV1 * edge2y);
        float tangentZ = f * (deltaV2 * edge1z - deltaV1 * edge2z);
        float tangentScale = rsqrt(tangentX * tangentX + tangentY * tangentY + tangentZ * tangentZ);
        tangentX *= tangentScale;
        tangentY *= tangentScale;
        tangentZ *= tangentScale;

        float bitangentX = f * (-deltaU2 * edge1x + deltaU1 * edge2x);
        float bitangentY = f * (-deltaU2 * edge1y + deltaU1 * edge2y);
        float bitangentZ = f * (-deltaU2 * edge1z + deltaU1 * edge2z);
        float bitangentScale = rsqrt(bitangentX * bitangentX + bitangentY * bitangentY + bitangentZ * bitangentZ);
        bitangentX *= bitangentScale;
        bitangentY *= bitangentScale;
        bitangentZ *= bitangentScale;

        // predicted bitangent = tangent x normal
        final float predictedX = tangentY * normalZ - tangentZ * normalY;
        final float predictedY = tangentZ * normalX - tangentX * normalZ;
        final float predictedZ = tangentX * normalY - tangentY * normalX;

        final float dot = (bitangentX * predictedX) + (bitangentY * predictedY) + (bitangentZ * predictedZ);
        final float tangentW = dot < 0.0f ? -1.0f : 1.0f;

        return packNormal(tangentX, tangentY, tangentZ, tangentW);
    }

    /**
     * Packs a normal and an extra value as four signed bytes, the same layout vanilla item
     * rendering uses.
     */
    public static int packNormal(float x, float y, float z, float w) {
        x = clamp(x);
        y = clamp(y);
        z = clamp(z);
        w = clamp(w);

        return ((int) (x * 127.0f) & 0xFF)
                | (((int) (y * 127.0f) & 0xFF) << 8)
                | (((int) (z * 127.0f) & 0xFF) << 16)
                | (((int) (w * 127.0f) & 0xFF) << 24);
    }

    private static float getPackedNormalComponent(int packedNormal, int component) {
        return ((byte) (packedNormal >> (8 * component))) / 127.0f;
    }

    private static float clamp(float value) {
        if (value < -1.0f) {
            return -1.0f;
        }

        if (value > 1.0f) {
            return 1.0f;
        }

        return value;
    }

    private static float rsqrt(float value) {
        if (value == 0.0f) {
            // Normalizing a zero-length vector leaves it zero-length.
            return 1.0f;
        }

        return (float) (1.0 / Math.sqrt(value));
    }
}
