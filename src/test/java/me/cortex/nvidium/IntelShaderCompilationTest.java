package me.cortex.nvidium;

import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.sodiumCompat.NvidiumCompactChunkVertex;
import me.cortex.nvidium.sodiumCompat.SodiumResultCompatibility;
import me.cortex.nvidium.util.GlslPreprocessor;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class IntelShaderCompilationTest {
    private static final int SPV_OP_CAPABILITY = 17;
    private static final int SPV_CAP_INT64 = 11;
    private static final int SPV_CAP_INT16 = 22;
    private static final int SPV_CAP_INT8 = 39;
    private static final int SPV_CAP_MESH_SHADING_EXT = 5283;
    private static final int SPV_CAP_PHYSICAL_STORAGE_BUFFER = 5347;

    private static List<String> resolveClasspathShader(Identifier id) {
        String resourcePath = "assets/" + id.getNamespace() + "/shaders/" + id.getPath();
        InputStream stream = IntelShaderCompilationTest.class.getClassLoader().getResourceAsStream(resourcePath);
        assertNotNull(stream, "Missing shader resource on classpath: " + resourcePath);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            return reader.lines().toList();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String preprocess(Identifier id, ShaderDefines.Builder defines) {
        defines.define("NVIDIUM_SUBGROUP_SIZE", 32);
        defines.define("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE");
        defines.define("TEXTURE_MAX_SCALE", String.valueOf(NvidiumCompactChunkVertex.TEXTURE_MAX_VALUE));
        return new GlslPreprocessor(defines.build(), IntelShaderCompilationTest::resolveClasspathShader).process(id);
    }

    private static Set<Integer> extractSpirvCapabilities(ByteBuffer spirvBytes) {
        IntBuffer words = spirvBytes.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        assertTrue(words.remaining() >= 5, "SPIR-V header too short");
        assertEquals(0x07230203, words.get(0), "Invalid SPIR-V magic number");

        Set<Integer> caps = new HashSet<>();
        int idx = 5;
        while (idx < words.remaining()) {
            int firstWord = words.get(idx);
            int wordCount = firstWord >>> 16;
            int opcode = firstWord & 0xFFFF;
            assertTrue(wordCount > 0, "Invalid SPIR-V instruction wordCount=0");
            if (opcode == SPV_OP_CAPABILITY && wordCount >= 2) {
                caps.add(words.get(idx + 1));
            }
            idx += wordCount;
        }
        return caps;
    }

    private static Set<Integer> compileAndCheck(VkPipeline.GlslCompiler compiler, VkShaderType type, String path, ShaderDefines.Builder defines) {
        Identifier id = Identifier.fromNamespaceAndPath("nvidium", path);
        String source = preprocess(id, defines);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer spirv = compiler.compileGlsl(stack, type, path, source);
            assertTrue(spirv.remaining() > 20, "Empty SPIR-V output for " + path);
            return extractSpirvCapabilities(spirv);
        }
    }

    private static ShaderDefines.Builder oitDefines(String stageMacro, boolean alphaOnly, boolean fog) {
        ShaderDefines.Builder b = ShaderDefines.builder()
                .define("TRANSLUCENT_PASS")
                .define("ALPHA_CUTOUT", 0.01f)
                .define("OIT")
                .define("OIT_WAVELET_RANK", 2)
                .define("OIT_COEFF_COUNT", 8)
                .define("OIT_COEFF_ATTACHMENT_COUNT", 2)
                .define(stageMacro);
        if (alphaOnly) {
            b.define("OIT_ALPHA_ONLY");
        }
        if (fog) {
            b.define("RENDER_FOG");
        }
        return b;
    }

    @Test
    void allIntelArcMeshShaderPermutationsCompileToValidSpirv() {
        try (VkPipeline.GlslCompiler compiler = new VkPipeline.GlslCompiler()) {
            // Occlusion & sorting stages
            compileAndCheck(compiler, VkShaderType.MESH, "occlusion/region_raster/mesh.glsl", ShaderDefines.builder());
            compileAndCheck(compiler, VkShaderType.FRAGMENT, "occlusion/region_raster/fragment.frag", ShaderDefines.builder());
            compileAndCheck(compiler, VkShaderType.FRAGMENT, "occlusion/region_raster/fragment.frag", ShaderDefines.builder().define("DEBUG"));

            compileAndCheck(compiler, VkShaderType.MESH, "occlusion/queries/region/mesh.glsl", ShaderDefines.builder());
            compileAndCheck(compiler, VkShaderType.FRAGMENT, "occlusion/queries/region/fragment.frag", ShaderDefines.builder());

            compileAndCheck(compiler, VkShaderType.TASK, "occlusion/section_raster/task.glsl", ShaderDefines.builder().define("STATISTICS_REGIONS"));
            compileAndCheck(compiler, VkShaderType.MESH, "occlusion/section_raster/mesh.glsl", ShaderDefines.builder());
            compileAndCheck(compiler, VkShaderType.FRAGMENT, "occlusion/section_raster/fragment.glsl", ShaderDefines.builder());
            compileAndCheck(compiler, VkShaderType.FRAGMENT, "occlusion/section_raster/fragment.glsl", ShaderDefines.builder().define("DEBUG"));

            compileAndCheck(compiler, VkShaderType.COMPUTE, "occlusion/command_buffer/command_buffer_builder.comp",
                    ShaderDefines.builder().define("STATISTICS_SECTIONS"));
            compileAndCheck(compiler, VkShaderType.COMPUTE, "sorting/region_section_sorter.comp", ShaderDefines.builder());

            // Primary & Temporal terrain across compact/Sodium vertex formats, fog, cull, and barycentrics
            for (boolean sodiumFmt : new boolean[]{false, true}) {
                for (boolean fog : new boolean[]{false, true}) {
                    for (boolean cull : new boolean[]{false, true}) {
                        for (boolean bary : new boolean[]{false, true}) {
                            var makeDefs = (java.util.function.Supplier<ShaderDefines.Builder>) () -> {
                                ShaderDefines.Builder b = ShaderDefines.builder();
                                if (sodiumFmt) b.define("USE_SODIUM_VERTEX_FORMAT");
                                if (fog) b.define("RENDER_FOG");
                                if (cull) b.define("CULL_DEGENERATE_TRIANGLES");
                                if (bary) b.define("USE_NV_FRAGMENT_SHADER_BARYCENTRIC");
                                b.define("STATISTICS_QUADS");
                                b.define("STATISTICS_CULL");
                                return b;
                            };

                            compileAndCheck(compiler, VkShaderType.TASK, "terrain/task.glsl", makeDefs.get());
                            compileAndCheck(compiler, VkShaderType.TASK, "terrain/temporal_task.glsl", makeDefs.get());
                            compileAndCheck(compiler, VkShaderType.MESH, "terrain/mesh.glsl", makeDefs.get());
                            compileAndCheck(compiler, VkShaderType.FRAGMENT, "terrain/frag.frag", makeDefs.get().define("ALPHA_CUTOUT", 0.5f));
                        }
                    }
                }
            }

            // Translucent & OIT permutations across all sorting modes
            for (TranslucencySortingLevel sort : TranslucencySortingLevel.values()) {
                for (boolean sodiumFmt : new boolean[]{false, true}) {
                    var makeTransDefs = (java.util.function.Supplier<ShaderDefines.Builder>) () -> {
                        ShaderDefines.Builder b = ShaderDefines.builder().define("RENDER_FOG");
                        if (sodiumFmt) b.define("USE_SODIUM_VERTEX_FORMAT");
                        if (sort == TranslucencySortingLevel.QUADS) b.define("TRANSLUCENCY_SORTING_QUADS");
                        if (sort == TranslucencySortingLevel.SODIUM) b.define("TRANSLUCENCY_SORTING_SODIUM");
                        return b;
                    };

                    compileAndCheck(compiler, VkShaderType.TASK, "terrain/translucent/task.glsl", makeTransDefs.get());
                    compileAndCheck(compiler, VkShaderType.MESH, "terrain/translucent/mesh.glsl", makeTransDefs.get());
                }
            }

            compileAndCheck(compiler, VkShaderType.FRAGMENT, "terrain/frag.frag", oitDefines("OIT_DEPTH_BOUNDS", true, true));
            compileAndCheck(compiler, VkShaderType.FRAGMENT, "terrain/frag.frag", oitDefines("OIT_TRANSMITTANCE", true, true));
            compileAndCheck(compiler, VkShaderType.FRAGMENT, "terrain/frag.frag", oitDefines("OIT_ACCUMULATE", false, true));
        }
    }

    @Test
    void allIntelComputeMdiPermutationsCompileWithZeroMeshOrBdaOrNarrowIntCapabilities() {
        try (VkPipeline.GlslCompiler compiler = new VkPipeline.GlslCompiler()) {
            RunnableCheck checkPure = (type, path, defs) -> {
                Set<Integer> caps = compileAndCheck(compiler, type, path, defs);
                assertFalse(caps.contains(SPV_CAP_MESH_SHADING_EXT), path + " must not require MeshShadingEXT");
                assertFalse(caps.contains(SPV_CAP_PHYSICAL_STORAGE_BUFFER), path + " must not require PhysicalStorageBufferAddresses (BDA)");
                assertFalse(caps.contains(SPV_CAP_INT64), path + " must not require Int64");
                assertFalse(caps.contains(SPV_CAP_INT16), path + " must not require Int16");
                assertFalse(caps.contains(SPV_CAP_INT8), path + " must not require Int8");
            };

            checkPure.run(VkShaderType.VERTEX, "mdi/region_raster.vert", ShaderDefines.builder());
            checkPure.run(VkShaderType.FRAGMENT, "mdi/region_raster.frag", ShaderDefines.builder());
            checkPure.run(VkShaderType.FRAGMENT, "mdi/region_raster.frag", ShaderDefines.builder().define("DEBUG"));

            checkPure.run(VkShaderType.COMPUTE, "mdi/section_cull.comp", ShaderDefines.builder().define("STATISTICS_REGIONS"));
            checkPure.run(VkShaderType.VERTEX, "mdi/section_raster.vert", ShaderDefines.builder());
            checkPure.run(VkShaderType.FRAGMENT, "mdi/section_raster.frag", ShaderDefines.builder());
            checkPure.run(VkShaderType.FRAGMENT, "mdi/section_raster.frag", ShaderDefines.builder().define("DEBUG"));

            checkPure.run(VkShaderType.COMPUTE, "mdi/region_section_sorter.comp", ShaderDefines.builder());
            checkPure.run(VkShaderType.COMPUTE, "mdi/command_buffer_builder.comp", ShaderDefines.builder().define("STATISTICS_SECTIONS"));

            checkPure.run(VkShaderType.COMPUTE, "mdi/terrain_meshlet_builder.comp", ShaderDefines.builder().define("STATISTICS_QUADS"));
            checkPure.run(VkShaderType.COMPUTE, "mdi/terrain_meshlet_builder.comp", ShaderDefines.builder().define("TEMPORAL_PASS"));

            for (boolean sodiumFmt : new boolean[]{false, true}) {
                for (TranslucencySortingLevel sort : TranslucencySortingLevel.values()) {
                    ShaderDefines.Builder b = ShaderDefines.builder().define("STATISTICS_QUADS");
                    if (sodiumFmt) b.define("USE_SODIUM_VERTEX_FORMAT");
                    if (sort == TranslucencySortingLevel.QUADS) b.define("TRANSLUCENCY_SORTING_QUADS");
                    if (sort == TranslucencySortingLevel.SODIUM) b.define("TRANSLUCENCY_SORTING_SODIUM");
                    checkPure.run(VkShaderType.COMPUTE, "mdi/translucent_meshlet_builder.comp", b);
                }

                for (boolean fog : new boolean[]{false, true}) {
                    ShaderDefines.Builder vb = ShaderDefines.builder();
                    if (sodiumFmt) vb.define("USE_SODIUM_VERTEX_FORMAT");
                    if (fog) vb.define("RENDER_FOG");
                    checkPure.run(VkShaderType.VERTEX, "mdi/terrain.vert", vb);

                    ShaderDefines.Builder fb = ShaderDefines.builder().define("ALPHA_CUTOUT", 0.5f);
                    if (fog) fb.define("RENDER_FOG");
                    checkPure.run(VkShaderType.FRAGMENT, "mdi/terrain.frag", fb);
                }
            }

            checkPure.run(VkShaderType.VERTEX, "mdi/terrain.vert", ShaderDefines.builder().define("OIT_ALPHA_ONLY"));
            checkPure.run(VkShaderType.FRAGMENT, "mdi/terrain.frag", oitDefines("OIT_DEPTH_BOUNDS", true, true));
            checkPure.run(VkShaderType.FRAGMENT, "mdi/terrain.frag", oitDefines("OIT_TRANSMITTANCE", true, true));
            checkPure.run(VkShaderType.FRAGMENT, "mdi/terrain.frag", oitDefines("OIT_ACCUMULATE", false, true));

            // Iris 1.12.3+ Vulkan GPU indirect command builders (must also compile as pure 32-bit SPIR-V on both Arc & Xe/UHD)
            checkPure.run(VkShaderType.COMPUTE, "iris/iris_terrain_indirect.comp", ShaderDefines.builder());
            checkPure.run(VkShaderType.COMPUTE, "iris/iris_shadow_indirect.comp", ShaderDefines.builder());
        }
    }

    @Test
    void irisExtendedVertexDecodingAndSectionLayoutAreConsistent() {
        assertEquals(64, SectionManager.SECTION_SIZE, "Section metadata must be 64-byte cache-line aligned");

        // Test 36-byte Iris XHFPTerrainVertex 20-bit deinterleaved position decoding at (-7.5, 4.25, 19.75)
        final int irisStride = 36;
        final int posMax = 1 << 20;
        float expectedX = -7.5f;
        float expectedY = 4.25f;
        float expectedZ = 19.75f;

        int qx = ((int) (((8.0f + expectedX) / 32.0f) * posMax)) & 0xFFFFF;
        int qy = ((int) (((8.0f + expectedY) / 32.0f) * posMax)) & 0xFFFFF;
        int qz = ((int) (((8.0f + expectedZ) / 32.0f) * posMax)) & 0xFFFFF;

        int hi = ((qx >>> 10) & 0x3FF) | (((qy >>> 10) & 0x3FF) << 10) | (((qz >>> 10) & 0x3FF) << 20);
        int lo = (qx & 0x3FF) | ((qy & 0x3FF) << 10) | ((qz & 0x3FF) << 20);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            long vertexPtr = stack.nmalloc(4, irisStride);
            MemoryUtil.memSet(vertexPtr, 0, irisStride);
            MemoryUtil.memPutInt(vertexPtr, hi);
            MemoryUtil.memPutInt(vertexPtr + 4L, lo);
            // Verify byte 19 (_draw_id local section index) fits inside a_LightAndData without disturbing position
            int localSecIdx = ((5 & 7) << 5) | ((3 & 7) << 2) | (2 & 3);
            MemoryUtil.memPutInt(vertexPtr + 16L, (localSecIdx & 0xFF) << 24);

            assertEquals(expectedX, SodiumResultCompatibility.decodeVertexX(vertexPtr, irisStride), 1e-3f);
            assertEquals(expectedY, SodiumResultCompatibility.decodeVertexY(vertexPtr, irisStride), 1e-3f);
            assertEquals(expectedZ, SodiumResultCompatibility.decodeVertexZ(vertexPtr, irisStride), 1e-3f);

            int drawIdByte = Byte.toUnsignedInt(MemoryUtil.memGetByte(vertexPtr + 19L));
            assertEquals(localSecIdx, drawIdByte);
            assertEquals(5, (drawIdByte >>> 5) & 7);
            assertEquals(2, drawIdByte & 3);
            assertEquals(3, (drawIdByte >>> 2) & 7);
        }

        // Verify computeRanges maps ModelQuadFacing segments accurately
        int[] segments = new int[14];
        segments[0] = 16; segments[1] = 2; // 16 vertices on POS_Z (2)
        segments[2] = 8;  segments[3] = 6; // 8 vertices on UNASSIGNED (6)
        int[] ranges = SodiumResultCompatibility.computeRanges(segments);
        assertEquals(0, ranges[2 * 2]);
        assertEquals(16, ranges[2 * 2 + 1]);
        assertEquals(16, ranges[6 * 2]);
        assertEquals(8, ranges[6 * 2 + 1]);
    }

    @Test
    void regionAndOrigin32BitUnpackingMatches64BitLayout() {
        int[][] testCases = {
                {0, 0, 0, 7, 3, 7, 255, 0},
                {-125, -4, 317, 5, 2, 6, 142, 713},
                {4095, -16, -8192, 1, 0, 4, 1, 1023}
        };

        for (int[] tc : testCases) {
            int posX = tc[0], posY = tc[1], posZ = tc[2];
            int sizeX = tc[3], sizeY = tc[4], sizeZ = tc[5];
            int lastIdx = tc[6], transformId = tc[7];

            long sizeBits = ((long) sizeY << 62) | ((long) sizeX << 59) | ((long) sizeZ << 56);
            long countBits = ((long) lastIdx) << 48;
            long xBits = ((long) posX & ((1L << 24) - 1)) << 24;
            long yBits = ((long) posY & ((1L << 24) - 1));
            long zBits = ((long) posZ & ((1L << 24) - 1)) << (64 - 24);
            long transBits = ((long) transformId) << (64 - 24 - 10);

            long a = sizeBits | countBits | xBits | yBits;
            long b = zBits | transBits;

            int regX = (int) a;
            int regY = (int) (a >>> 32);
            int regZ = (int) b;
            int regW = (int) (b >>> 32);

            // Mirror mdi_scene.glsl 32-bit unpackers
            int uSizeX = (regY >>> 27) & 7;
            int uSizeY = (regY >>> 30) & 3;
            int uSizeZ = (regY >>> 24) & 7;
            int uCount = (regY >>> 16) & 0xFF;
            int uTrans = ((regZ >>> 30) | (regW << 2)) & 0x3FF;
            int rawX = ((regX >>> 24) | (regY << 8)) & 0xFFFFFF;
            int uPosX = (rawX << 8) >> 8;
            int uPosY = (regX << 8) >> 8;
            int uPosZ = regW >> 8;

            assertEquals(sizeX, uSizeX);
            assertEquals(sizeY, uSizeY);
            assertEquals(sizeZ, uSizeZ);
            assertEquals(lastIdx, uCount);
            assertEquals(transformId, uTrans);
            assertEquals(posX, uPosX);
            assertEquals(posY, uPosY);
            assertEquals(posZ, uPosZ);

            // Origin unpack test
            long packedOrigin = (posX & 0x1FFFFFFL) | (((long) (posZ & 0x1FFFFFF)) << 25) | (((long) (posY & 0x3FFF)) << 50);
            int valX = (int) packedOrigin;
            int valY = (int) (packedOrigin >>> 32);
            int oX = ((valX & 0x1FFFFFF) << 7) >> 7;
            int oZ = ((((valX >>> 25) | (valY << 7)) & 0x1FFFFFF) << 7) >> 7;
            int oY = (((valY >>> 18) & 0x3FFF) << 18) >> 18;

            assertEquals(posX, oX);
            assertEquals(posY, oY);
            assertEquals(posZ, oZ);
        }
    }

    @FunctionalInterface
    private interface RunnableCheck {
        void run(VkShaderType type, String path, ShaderDefines.Builder defines);
    }
}
