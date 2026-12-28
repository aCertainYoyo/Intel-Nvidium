package me.cortex.nvidium;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.intel.IntelMemoryBudget;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.cortex.nvidium.sodiumCompat.NvidiumCompactChunkVertex;
import me.cortex.nvidium.util.DownloadTaskStream;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.cortex.nvidium.vk.VkFencePool;
import me.cortex.nvidium.vk.VkRenderDevice;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkSortOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkMeshFormats;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.oit.OitStage;
import org.joml.Matrix4fc;

import java.util.ArrayList;

public class NvidiumWorldRenderer {
    private final VkRenderDevice device;

    private final VkFencePool fencePool;
    private final UploadingBufferStream uploadStream;
    private final DownloadTaskStream downloadStream;

    private final boolean irisMode;
    private final int vertexFormatSize;
    private final SectionManager sectionManager;
    private final RenderPipeline renderPipeline;

    private long max_geometry_memory;
    private long last_sample_time;

    public NvidiumWorldRenderer() {
        this(
                IrisCheck.shouldUseIrisTerrainPath(),
                IrisCheck.resolveChunkVertexType(ChunkMeshFormats.COMPACT).getVertexFormat().getVertexSize()
        );
    }

    public NvidiumWorldRenderer(boolean irisMode, int vertexFormatSize) {
        this.irisMode = irisMode;
        this.vertexFormatSize = vertexFormatSize > 0
                ? vertexFormatSize
                : (Nvidium.config.use_sodium_vertex_format
                        ? ChunkMeshFormats.COMPACT.getVertexFormat().getVertexSize()
                        : NvidiumCompactChunkVertex.STRIDE);

        this.device = new VkRenderDevice();
        int frames = 3;
        this.fencePool = new VkFencePool(device.getVkDevice());
        this.uploadStream = new UploadingBufferStream(device, 32_000_000L);
        this.downloadStream = new DownloadTaskStream(device, frames, 8_000_000L);

        update_allowed_memory();
        this.sectionManager = new SectionManager(
                device,
                fencePool,
                max_geometry_memory * 1024L * 1024L,
                uploadStream,
                this.vertexFormatSize,
                this
        );
        this.renderPipeline = new RenderPipeline(device, uploadStream, downloadStream, sectionManager, this.irisMode);
    }

    public boolean isIrisMode() {
        return this.irisMode;
    }

    public int getVertexFormatSize() {
        return this.vertexFormatSize;
    }

    public boolean matchesCurrentIrisState() {
        boolean wantIris = IrisCheck.shouldUseIrisTerrainPath();
        if (this.irisMode != wantIris) {
            return false;
        }
        int expectedStride = IrisCheck.resolveChunkVertexType(ChunkMeshFormats.COMPACT).getVertexFormat().getVertexSize();
        return this.vertexFormatSize == expectedStride;
    }

    public void enqueueRegionSort(int regionId) {
        this.renderPipeline.enqueueRegionSort(regionId);
    }

    public void delete() {
        renderPipeline.delete();
        uploadStream.delete();
        downloadStream.delete();
        sectionManager.destroy();
        fencePool.free();
    }

    public void reloadShaders() {
        renderPipeline.reloadShaders();
    }

    public void prepareFrame(Viewport viewport, FogParameters fogParameters, ChunkRenderMatrices crm, double px, double py, double pz) {
        renderPipeline.prepareFrame(viewport, fogParameters, crm, px, py, pz);
    }

    public void prepareIrisShadowFrame(Viewport shadowViewport, double px, double py, double pz) {
        renderPipeline.prepareIrisShadowFrame(shadowViewport, px, py, pz);
    }

    public void renderFrame(TerrainRenderPass pass, FrontendRenderPass renderPass, GpuSampler terrainSampler) {
        renderPipeline.renderFrame(pass, renderPass, terrainSampler);
        tickMemoryBudgetAndEviction();
    }

    public void renderIrisMainSolid(
            TerrainRenderPass pass,
            FrontendRenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        renderPipeline.renderIrisMainSolid(pass, renderPass, chunkRenderer, uniformBufferManager, terrainSampler, cameraTransform, stage);
        tickMemoryBudgetAndEviction();
    }

    public void renderIrisMainPass(
            TerrainRenderPass pass,
            FrontendRenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        renderPipeline.renderIrisMainPass(pass, renderPass, chunkRenderer, uniformBufferManager, terrainSampler, cameraTransform, stage);
    }

    public void renderIrisShadowPass(
            TerrainRenderPass pass,
            RenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        renderPipeline.renderIrisShadowPass(pass, renderPass, chunkRenderer, uniformBufferManager, terrainSampler, cameraTransform, stage);
    }

    private void tickMemoryBudgetAndEviction() {
        int safetyMarginMB = (Nvidium.GPU_CAPS != null && Nvidium.GPU_CAPS.isIntegrated) ? 64 : 100;
        int maxEvictionsPerFrame = 8;
        while (maxEvictionsPerFrame-- > 0 && sectionManager.terrainAreana.getUsedMB() > Math.max(128L, max_geometry_memory - safetyMarginMB)) {
            renderPipeline.removeARegion();
        }

        if (Nvidium.config.automatic_memory && (System.currentTimeMillis() - last_sample_time) > 30_000L) {
            last_sample_time = System.currentTimeMillis();
            update_allowed_memory();
        }
    }

    public void renderTranslucent(TerrainRenderPass pass, FrontendRenderPass renderPass, GpuSampler terrainSampler, OitStage stage) {
        this.renderPipeline.renderTranslucent(pass, renderPass, terrainSampler, stage);
    }

    public void endFrame() {
        this.renderPipeline.endFrame();
    }

    public void deleteSection(RenderSection section) {
        this.sectionManager.deleteSection(section);
    }

    public void uploadBuildResult(BuilderTaskOutput buildOutput) {
        if (buildOutput instanceof ChunkBuildOutput chunkBuildOutput) {
            this.sectionManager.uploadChunkBuildResult(chunkBuildOutput);
        }
        if (!this.irisMode
                && buildOutput instanceof ChunkSortOutput chunkSortOutput
                && chunkSortOutput.getSorter() != null
                && Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.SODIUM) {
            this.sectionManager.uploadChunkSort(chunkSortOutput);
        }
    }

    public void addDebugInfo(ArrayList<String> debugInfo) {
        debugInfo.add("Using Intel-Nvidium renderer: " + Nvidium.MOD_VERSION);
        if (this.irisMode) {
            debugInfo.add("Iris Mode: Active (GPU Occlusion + Vulkan Indirect"
                    + (Nvidium.SUPPORTS_DRAW_INDIRECT_COUNT ? "Count" : "")
                    + ", " + this.vertexFormatSize + "B ext-vertex)");
        }
        debugInfo.add("Pipeline: " + (Nvidium.USE_MESH_SHADER_PIPELINE ? "Vulkan Mesh Shader (VK_EXT_mesh_shader)" : "Vulkan Compute-MDI (Vertex Pulling)")
                + (Nvidium.SUPPORT_SUBGROUP_SIZE_32_LOCK ? " [SIMD32]" : ""));
        if (Nvidium.GPU_CAPS != null) {
            debugInfo.add("GPU Arch: " + Nvidium.GPU_CAPS.architectureLabel);
        }
        debugInfo.add("Memory limit: " + max_geometry_memory + " MiB" + (Nvidium.config.automatic_memory ? " (Auto)" : ""));
        debugInfo.add("Terrain Memory: " + sectionManager.terrainAreana.getAllocatedMB()
                + (Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER ? " MiB (Sparse)" : " MiB (VMA Arena)"));
        debugInfo.add(String.format("Fragmentation: %.2f", sectionManager.terrainAreana.getFragmentation() * 100.0f));
        debugInfo.add("Regions: " + sectionManager.getRegionManager().regionCount() + "/" + sectionManager.getRegionManager().maxRegions());
        this.renderPipeline.addDebugInfo(debugInfo);
    }

    private void update_allowed_memory() {
        if (Nvidium.config.automatic_memory) {
            long currentArenaBytes = sectionManager != null ? sectionManager.terrainAreana.getMemoryUsed() : 0L;
            var vkPhys = device.getVkDevice().vkDevice().getPhysicalDevice();
            max_geometry_memory = IntelMemoryBudget.computeAutomaticBudgetMB(vkPhys, Nvidium.GPU_CAPS, currentArenaBytes);
        } else {
            max_geometry_memory = Math.max(512L, Nvidium.config.max_geometry_memory);
        }
    }

    public void updateAllowedMemory() {
        update_allowed_memory();
    }

    public SectionManager getSectionManager() {
        return sectionManager;
    }

    public long getMaxGeometryMemory() {
        return max_geometry_memory;
    }

    public void setTransformation(int id, Matrix4fc transform) {
        this.renderPipeline.setTransformation(id, transform);
    }

    public void setOrigin(int id, int x, int y, int z) {
        this.renderPipeline.setOrigin(id, x, y, z);
    }
}
