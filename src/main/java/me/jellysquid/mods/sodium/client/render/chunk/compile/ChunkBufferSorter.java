package me.jellysquid.mods.sodium.client.render.chunk.compile;

import com.google.common.primitives.Floats;
import it.unimi.dsi.fastutil.ints.AbstractIntComparator;
import it.unimi.dsi.fastutil.ints.IntArrays;
import me.jellysquid.mods.sodium.client.gl.util.BufferSlice;
import me.jellysquid.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import me.jellysquid.mods.sodium.client.model.vertex.type.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.data.ChunkMeshData;
import me.jellysquid.mods.sodium.client.render.chunk.data.TranslucencySortLevel;
import me.jellysquid.mods.sodium.client.render.chunk.format.hfp.HFPModelVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.format.sfp.SFPModelVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.format.xhfp.XHFPModelVertexType;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.BitSet;
import java.util.Map;

public class ChunkBufferSorter {
    private static final ThreadLocal<SortScratch> SCRATCH = new ThreadLocal<SortScratch>() {
        @Override
        protected SortScratch initialValue() {
            return new SortScratch();
        }
    };

    private static final float[][] FACE_NORMALS = {
            {0.0F, 1.0F, 0.0F},   // UP
            {0.0F, -1.0F, 0.0F},  // DOWN
            {1.0F, 0.0F, 0.0F},   // EAST
            {-1.0F, 0.0F, 0.0F},  // WEST
            {0.0F, 0.0F, 1.0F},   // SOUTH
            {0.0F, 0.0F, -1.0F},  // NORTH
            {0.0F, 0.0F, 0.0F}    // UNASSIGNED
    };

    /**
     * Classifies a translucent mesh before sorting. The mesh is split into facing
     * slices by the mesher, so the facing normal is available without recomputing
     * cross products. A section with quads on one plane needs no order at all; a
     * section whose quads are all parallel has one static order; anything else is
     * dynamic and must be re-sorted as the camera moves.
     */
    public static TranslucencySortLevel classify(ChunkVertexType vertexType, ByteBuffer buffer, ChunkMeshData meshData) {
        boolean isCompact;

        if (vertexType.getClass() == HFPModelVertexType.class ||
                vertexType.getClass() == XHFPModelVertexType.class) {
            isCompact = true;
        } else if (vertexType.getClass() == SFPModelVertexType.class) {
            isCompact = false;
        } else {
            // Unknown format: keep the old dynamic path; sortStandardFormat also
            // refuses to touch it, so the result matches the previous behaviour.
            return TranslucencySortLevel.DYNAMIC;
        }

        int quadStride = vertexType.getBufferVertexFormat().getStride();
        float refX = 0.0F, refY = 0.0F, refZ = 0.0F;
        boolean hasRef = false;
        float min = Float.POSITIVE_INFINITY;
        float max = Float.NEGATIVE_INFINITY;
        int quadCount = 0;

        for (Map.Entry<ModelQuadFacing, BufferSlice> entry : meshData.getSlices()) {
            ModelQuadFacing facing = entry.getKey();

            if (facing == ModelQuadFacing.UNASSIGNED) {
                return TranslucencySortLevel.DYNAMIC;
            }

            float[] normal = FACE_NORMALS[facing.ordinal()];

            if (!hasRef) {
                refX = normal[0];
                refY = normal[1];
                refZ = normal[2];
                hasRef = true;
            } else if (Math.abs((refX * normal[0]) + (refY * normal[1]) + (refZ * normal[2])) < 0.999F) {
                return TranslucencySortLevel.DYNAMIC;
            }

            BufferSlice slice = entry.getValue();
            int sliceQuads = slice.len / quadStride / 4;

            if (sliceQuads <= 0) {
                continue;
            }

            if (isCompact) {
                ShortBuffer shortBuffer = buffer.asShortBuffer();
                int vertexSizeShort = quadStride / 2;
                int base = slice.start / 2;

                for (int quadIdx = 0; quadIdx < sliceQuads; quadIdx++) {
                    int quad = base + (quadIdx * quadStride * 2);
                    float cx = 0.0F, cy = 0.0F, cz = 0.0F;

                    for (int vertex = 0; vertex < 4; vertex++) {
                        int offset = quad + (vertex * vertexSizeShort);
                        cx += normalizeShort(shortBuffer.get(offset));
                        cy += normalizeShort(shortBuffer.get(offset + 1));
                        cz += normalizeShort(shortBuffer.get(offset + 2));
                    }

                    float plane = (refX * cx + refY * cy + refZ * cz) * 0.25F;

                    if (plane < min) {
                        min = plane;
                    }

                    if (plane > max) {
                        max = plane;
                    }

                    quadCount++;
                }
            } else {
                FloatBuffer floatBuffer = buffer.asFloatBuffer();
                int vertexSizeFloat = quadStride / 4;
                int base = slice.start / 4;

                for (int quadIdx = 0; quadIdx < sliceQuads; quadIdx++) {
                    int quad = base + (quadIdx * quadStride);
                    float cx = 0.0F, cy = 0.0F, cz = 0.0F;

                    for (int vertex = 0; vertex < 4; vertex++) {
                        int offset = quad + (vertex * vertexSizeFloat);
                        cx += floatBuffer.get(offset);
                        cy += floatBuffer.get(offset + 1);
                        cz += floatBuffer.get(offset + 2);
                    }

                    float plane = (refX * cx + refY * cy + refZ * cz) * 0.25F;

                    if (plane < min) {
                        min = plane;
                    }

                    if (plane > max) {
                        max = plane;
                    }

                    quadCount++;
                }
            }
        }

        if (!hasRef || quadCount <= 1) {
            return TranslucencySortLevel.NONE;
        }

        return (max - min) < 0.01F ? TranslucencySortLevel.NONE : TranslucencySortLevel.STATIC;
    }

    public static void sortStandardFormat(ChunkVertexType vertexType, ByteBuffer buffer, int bufferLen, float x, float y, float z) {
        boolean isCompact;

        if(vertexType.getClass() == HFPModelVertexType.class ||
                vertexType.getClass() == XHFPModelVertexType.class) {
            // Both formats store the position as the first three unsigned shorts of each vertex.
            isCompact = true;
        } else if(vertexType.getClass() == SFPModelVertexType.class) {
            isCompact = false;
        } else
            return; // ignore unsupported vertex types to avoid corruption

        // Quad stride by Float size
        int quadStride = vertexType.getBufferVertexFormat().getStride();

        int quadStart = ((Buffer)buffer).position();
        int quadCount = bufferLen/quadStride/4;

        SortScratch scratch = SCRATCH.get();

        float[] distanceArray = scratch.distances(quadCount);
        int[] indicesArray = scratch.indices(quadCount);

        if(isCompact) {
            ShortBuffer shortBuffer = buffer.asShortBuffer();
            int vertexSizeShort = quadStride / 2;
            for (int quadIdx = 0; quadIdx < quadCount; ++quadIdx) {
                distanceArray[quadIdx] = getDistanceSqHFP(shortBuffer, x, y, z, vertexSizeShort, quadStart + (quadIdx * quadStride * 2));
                indicesArray[quadIdx] = quadIdx;
            }
        } else {
            FloatBuffer floatBuffer = buffer.asFloatBuffer();
            int vertexSizeInteger = quadStride / 4;
            for (int quadIdx = 0; quadIdx < quadCount; ++quadIdx) {
                distanceArray[quadIdx] = getDistanceSqSFP(floatBuffer, x, y, z, vertexSizeInteger, quadStart + (quadIdx * quadStride));
                indicesArray[quadIdx] = quadIdx;
            }
        }

        IntArrays.mergeSort(indicesArray, 0, quadCount, scratch.comparator);

        rearrangeQuads(buffer, indicesArray, quadCount, quadStride, quadStart, scratch);
    }

    private static final class SortScratch {
        private float[] distances = new float[0];
        private int[] indices = new int[0];
        private final BitSet bits = new BitSet();
        private final FloatBuffer tmp = FloatBuffer.allocate(64);

        private final AbstractIntComparator comparator = new AbstractIntComparator() {
            @Override
            public int compare(int a, int b) {
                return Floats.compare(SortScratch.this.distances[b], SortScratch.this.distances[a]);
            }
        };

        private float[] distances(int count) {
            if (this.distances.length < count) {
                this.distances = new float[nextPowerOfTwo(count)];
            }

            return this.distances;
        }

        private int[] indices(int count) {
            if (this.indices.length < count) {
                this.indices = new int[nextPowerOfTwo(count)];
            }

            return this.indices;
        }

        private static int nextPowerOfTwo(int value) {
            if (value <= 1) {
                return 1;
            }

            int highest = Integer.highestOneBit(value - 1);

            return highest >= (1 << 30) ? value : highest << 1;
        }
    }

    private static void rearrangeQuads(ByteBuffer quadBuffer, int[] indicesArray, int quadCount, int quadStride, int quadStart, SortScratch scratch) {
        FloatBuffer floatBuffer = quadBuffer.asFloatBuffer();
        BitSet bits = scratch.bits;
        bits.clear();

        FloatBuffer tmp = scratch.tmp;
        ((Buffer) tmp).clear();

        for (int l = bits.nextClearBit(0); l < quadCount; l = bits.nextClearBit(l + 1)) {
            int m = indicesArray[l];

            if (m != l) {
                sliceQuad(floatBuffer, m, quadStride, quadStart);
                ((Buffer)tmp).clear();
                tmp.put(floatBuffer);

                int n = m;

                for (int o = indicesArray[m]; n != l; o = indicesArray[o]) {
                    sliceQuad(floatBuffer, o, quadStride, quadStart);
                    FloatBuffer floatBuffer3 = floatBuffer.slice();

                    sliceQuad(floatBuffer, n, quadStride, quadStart);
                    floatBuffer.put(floatBuffer3);

                    bits.set(n);
                    n = o;
                }

                sliceQuad(floatBuffer, l, quadStride, quadStart);
                ((Buffer)tmp).flip();

                floatBuffer.put(tmp);
            }

            bits.set(l);
        }
    }

    private static void sliceQuad(FloatBuffer floatBuffer, int quadIdx, int quadStride, int quadStart) {
        int base = quadStart + (quadIdx * quadStride);

        ((Buffer)floatBuffer).limit(base + quadStride);
        ((Buffer)floatBuffer).position(base);
    }

    private static float getDistanceSqSFP(FloatBuffer buffer, float xCenter, float yCenter, float zCenter, int stride, int start) {
        int vertexBase = start;
        float x1 = buffer.get(vertexBase);
        float y1 = buffer.get(vertexBase + 1);
        float z1 = buffer.get(vertexBase + 2);

        //System.out.println("camera: " + xCenter + "," + yCenter + "," + zCenter);
        //System.out.println("buffer1: " + x1 + "," + y1 + "," + z1);

        vertexBase += stride;
        float x2 = buffer.get(vertexBase);
        float y2 = buffer.get(vertexBase + 1);
        float z2 = buffer.get(vertexBase + 2);
        //System.out.println("buffer2: " + x2 + "," + y2 + "," + z2);

        vertexBase += stride;
        float x3 = buffer.get(vertexBase);
        float y3 = buffer.get(vertexBase + 1);
        float z3 = buffer.get(vertexBase + 2);
        //System.out.println("buffer3: " + x3 + "," + y3 + "," + z3);

        vertexBase += stride;
        float x4 = buffer.get(vertexBase);
        float y4 = buffer.get(vertexBase + 1);
        float z4 = buffer.get(vertexBase + 2);
        //System.out.println("buffer4: " + x4 + "," + y4 + "," + z4);

        float xDist = ((x1 + x2 + x3 + x4) * 0.25F) - xCenter;
        float yDist = ((y1 + y2 + y3 + y4) * 0.25F) - yCenter;
        float zDist = ((z1 + z2 + z3 + z4) * 0.25F) - zCenter;

        return (xDist * xDist) + (yDist * yDist) + (zDist * zDist);
    }

    private static float normalizeShort(short s) {
        return (float)Short.toUnsignedInt(s) / 2048.0f;
    }

    private static float getDistanceSqHFP(ShortBuffer buffer, float xCenter, float yCenter, float zCenter, int stride, int start) {
        int vertexBase = start;
        float x1 = normalizeShort(buffer.get(vertexBase));
        float y1 = normalizeShort(buffer.get(vertexBase + 1));
        float z1 = normalizeShort(buffer.get(vertexBase + 2));

        //System.out.println("camera: " + xCenter + "," + yCenter + "," + zCenter);
        //System.out.println("buffer1: " + x1 + "," + y1 + "," + z1);

        vertexBase += stride;
        float x2 = normalizeShort(buffer.get(vertexBase));
        float y2 = normalizeShort(buffer.get(vertexBase + 1));
        float z2 = normalizeShort(buffer.get(vertexBase + 2));
        //System.out.println("buffer2: " + x2 + "," + y2 + "," + z2);

        vertexBase += stride;
        float x3 = normalizeShort(buffer.get(vertexBase));
        float y3 = normalizeShort(buffer.get(vertexBase + 1));
        float z3 = normalizeShort(buffer.get(vertexBase + 2));
        //System.out.println("buffer3: " + x3 + "," + y3 + "," + z3);

        vertexBase += stride;
        float x4 = normalizeShort(buffer.get(vertexBase));
        float y4 = normalizeShort(buffer.get(vertexBase + 1));
        float z4 = normalizeShort(buffer.get(vertexBase + 2));
        //System.out.println("buffer4: " + x4 + "," + y4 + "," + z4);

        float xDist = ((x1 + x2 + x3 + x4) * 0.25F) - xCenter;
        float yDist = ((y1 + y2 + y3 + y4) * 0.25F) - yCenter;
        float zDist = ((z1 + z2 + z3 + z4) * 0.25F) - zCenter;

        return (xDist * xDist) + (yDist * yDist) + (zDist * zDist);
    }
}
