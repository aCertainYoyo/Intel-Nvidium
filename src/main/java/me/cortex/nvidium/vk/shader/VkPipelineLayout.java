package me.cortex.nvidium.vk.shader;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

public class VkPipelineLayout {
    public static final int MDI_STORAGE_BINDING_COUNT = 17;

    private final VkRenderDevice vkDevice;
    private final long pipelineLayout;
    private final long pushDescriptorSetLayout;
    private final long mdiDescriptorSetLayout;
    private final long mdiDescriptorPool;
    private final long mdiDescriptorSet;

    public VkPipelineLayout(VkRenderDevice device) {
        this.vkDevice = device;
        VkDevice rawDevice = vkDevice.getVkDevice().vkDevice();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(6, stack);

            // Binding 0: Scene UBO
            bindings.get(0)
                    .binding(0)
                    .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1)
                    .stageFlags(Nvidium.sceneUboShaderStages());

            // Binding 1: Terrain Atlas Sampler
            bindings.get(1)
                    .binding(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);

            // Binding 2: Lightmap Sampler
            bindings.get(2)
                    .binding(2)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .stageFlags(Nvidium.lightSamplerShaderStages());

            // Binding 3..5: OIT Samplers (DepthBoundsSampler, Coeff0, Coeff1)
            for (int i = 3; i <= 5; i++) {
                bindings.get(i)
                        .binding(i)
                        .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1)
                        .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            }

            VkDescriptorSetLayoutCreateInfo setLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);

            LongBuffer pSetLayout = stack.mallocLong(1);
            int result = vkCreateDescriptorSetLayout(rawDevice, setLayoutInfo, null, pSetLayout);
            if (result != VK_SUCCESS) {
                throw new RuntimeException("vkCreateDescriptorSetLayout (set 0) failed: " + result);
            }
            this.pushDescriptorSetLayout = pSetLayout.get(0);

            LongBuffer setLayouts;
            if (!Nvidium.USE_MESH_SHADER_PIPELINE) {
                int mdiStages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT | VK_SHADER_STAGE_COMPUTE_BIT;
                VkDescriptorSetLayoutBinding.Buffer mdiBindings = VkDescriptorSetLayoutBinding.calloc(MDI_STORAGE_BINDING_COUNT, stack);
                for (int b = 0; b < MDI_STORAGE_BINDING_COUNT; b++) {
                    mdiBindings.get(b)
                            .binding(b)
                            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .descriptorCount(1)
                            .stageFlags(mdiStages);
                }

                VkDescriptorSetLayoutCreateInfo mdiSetInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                        .sType$Default()
                        .pBindings(mdiBindings);

                result = vkCreateDescriptorSetLayout(rawDevice, mdiSetInfo, null, pSetLayout);
                if (result != VK_SUCCESS) {
                    throw new RuntimeException("vkCreateDescriptorSetLayout (set 1 MDI) failed: " + result);
                }
                this.mdiDescriptorSetLayout = pSetLayout.get(0);

                VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(1, stack);
                poolSizes.get(0)
                        .type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .descriptorCount(MDI_STORAGE_BINDING_COUNT);

                VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                        .sType$Default()
                        .maxSets(1)
                        .pPoolSizes(poolSizes);

                LongBuffer pPool = stack.mallocLong(1);
                result = vkCreateDescriptorPool(rawDevice, poolInfo, null, pPool);
                if (result != VK_SUCCESS) {
                    throw new RuntimeException("vkCreateDescriptorPool (MDI) failed: " + result);
                }
                this.mdiDescriptorPool = pPool.get(0);

                VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                        .sType$Default()
                        .descriptorPool(this.mdiDescriptorPool)
                        .pSetLayouts(stack.longs(this.mdiDescriptorSetLayout));

                LongBuffer pDescSet = stack.mallocLong(1);
                result = vkAllocateDescriptorSets(rawDevice, allocInfo, pDescSet);
                if (result != VK_SUCCESS) {
                    throw new RuntimeException("vkAllocateDescriptorSets (MDI) failed: " + result);
                }
                this.mdiDescriptorSet = pDescSet.get(0);
                setLayouts = stack.longs(this.pushDescriptorSetLayout, this.mdiDescriptorSetLayout);
            } else {
                this.mdiDescriptorSetLayout = VK_NULL_HANDLE;
                this.mdiDescriptorPool = VK_NULL_HANDLE;
                this.mdiDescriptorSet = VK_NULL_HANDLE;
                setLayouts = stack.longs(this.pushDescriptorSetLayout);
            }

            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .pSetLayouts(setLayouts);

            LongBuffer pLayout = stack.mallocLong(1);
            result = vkCreatePipelineLayout(rawDevice, layoutInfo, null, pLayout);
            if (result != VK_SUCCESS) {
                throw new RuntimeException("Failed to create pipeline layout: " + result);
            }
            this.pipelineLayout = pLayout.get(0);
        }
    }

    public void updateMdiStorageBuffers(VkBuffer... buffers) {
        if (this.mdiDescriptorSet == VK_NULL_HANDLE) {
            return;
        }
        if (buffers.length != MDI_STORAGE_BINDING_COUNT) {
            throw new IllegalArgumentException("Expected " + MDI_STORAGE_BINDING_COUNT + " MDI storage buffers, got " + buffers.length);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(MDI_STORAGE_BINDING_COUNT, stack);
            VkDescriptorBufferInfo.Buffer infos = VkDescriptorBufferInfo.calloc(MDI_STORAGE_BINDING_COUNT, stack);

            for (int i = 0; i < MDI_STORAGE_BINDING_COUNT; i++) {
                infos.get(i)
                        .buffer(buffers[i].getHandle())
                        .offset(0)
                        .range(VK_WHOLE_SIZE);

                writes.get(i)
                        .sType$Default()
                        .dstSet(this.mdiDescriptorSet)
                        .dstBinding(i)
                        .dstArrayElement(0)
                        .descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(VkDescriptorBufferInfo.create(infos.get(i).address(), 1));
            }
            vkUpdateDescriptorSets(vkDevice.getVkDevice().vkDevice(), writes, null);
        }
    }

    public void bindMdiDescriptorSet(VkCommandBuffer commandBuffer, int bindPoint) {
        if (this.mdiDescriptorSet == VK_NULL_HANDLE) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            vkCmdBindDescriptorSets(commandBuffer, bindPoint, this.pipelineLayout, 1, stack.longs(this.mdiDescriptorSet), null);
        }
    }

    public long layout() {
        return this.pipelineLayout;
    }

    public void delete() {
        VkDevice rawDevice = vkDevice.getVkDevice().vkDevice();
        vkDestroyPipelineLayout(rawDevice, pipelineLayout, null);
        if (mdiDescriptorPool != VK_NULL_HANDLE) {
            vkDestroyDescriptorPool(rawDevice, mdiDescriptorPool, null);
        }
        if (mdiDescriptorSetLayout != VK_NULL_HANDLE) {
            vkDestroyDescriptorSetLayout(rawDevice, mdiDescriptorSetLayout, null);
        }
        vkDestroyDescriptorSetLayout(rawDevice, pushDescriptorSetLayout, null);
    }
}
