// The same Vulkan work through Android's driver (Qualcomm) and through Ubuntu's (Turnip): how much does the driver cost?
// Nothing is drawn. build: scripts/gpubench.sh.   gpubench [seconds per test]   prints rates, higher is better.
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#include "gpubench.h"     // spv0..spv7, made from gpubench.comp

#define FUNCTIONS(X) X(EnumeratePhysicalDevices) X(GetPhysicalDeviceProperties2) X(GetPhysicalDeviceMemoryProperties) X(GetPhysicalDeviceQueueFamilyProperties) X(CreateDevice) X(GetDeviceQueue) \
    X(CreateBuffer) X(GetBufferMemoryRequirements) X(BindBufferMemory) X(CreateImage) X(GetImageMemoryRequirements) X(BindImageMemory) X(AllocateMemory) X(CreateImageView) X(CreateSampler) \
    X(CreateDescriptorSetLayout) X(CreatePipelineLayout) X(CreateShaderModule) X(CreateComputePipelines) X(CreateDescriptorPool) X(AllocateDescriptorSets) X(UpdateDescriptorSets) \
    X(CreateCommandPool) X(AllocateCommandBuffers) X(BeginCommandBuffer) X(EndCommandBuffer) X(CmdBindPipeline) X(CmdBindDescriptorSets) X(CmdPushConstants) X(CmdDispatch) X(CmdPipelineBarrier) \
    X(CmdClearColorImage) X(CmdFillBuffer) X(CmdResetQueryPool) X(CmdWriteTimestamp) X(CreateQueryPool) X(GetQueryPoolResults) X(QueueSubmit) X(QueueWaitIdle) X(CreateFence) X(WaitForFences) X(ResetFences) X(MapMemory)
#define DECLARE(f) static PFN_vk##f vk##f;
FUNCTIONS(DECLARE)
#define OK(call) do { VkResult r_ = call; if (r_) { printf("%s: %d\n", #call, r_); exit(1); } } while (0)

enum { N = 1 << 20, MEM = 4 << 20 };         // invocations; vec4s in a buffer (64 MB)
static VkPhysicalDevice gpu; static VkDevice dev; static VkQueue queue; static VkCommandBuffer cmd; static VkPipelineLayout layout;
static VkDescriptorSet set; static VkQueryPool queries; static VkFence fence; static double tick;
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec * 1e-9; }

static VkDeviceMemory memory(VkMemoryRequirements m)
{
    VkPhysicalDeviceMemoryProperties p; vkGetPhysicalDeviceMemoryProperties(gpu, &p);
    for (uint32_t i = 0; i < p.memoryTypeCount; i++) if (m.memoryTypeBits >> i & 1 && p.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) {
        VkDeviceMemory out; VkMemoryAllocateInfo a = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = m.size, .memoryTypeIndex = i};
        OK(vkAllocateMemory(dev, &a, NULL, &out)); return out;
    }
    exit(1);
}

static VkBuffer buffer(void)
{
    VkBuffer b; VkMemoryRequirements m; VkBufferCreateInfo c = {VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = MEM * 16ull, .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT};
    OK(vkCreateBuffer(dev, &c, NULL, &b)); vkGetBufferMemoryRequirements(dev, b, &m); OK(vkBindBufferMemory(dev, b, memory(m), 0)); return b;
}

static void begin(void) { VkCommandBufferBeginInfo b = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT}; OK(vkBeginCommandBuffer(cmd, &b)); }
static void run(void)
{
    VkSubmitInfo s = {VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd};
    OK(vkEndCommandBuffer(cmd)); OK(vkResetFences(dev, 1, &fence)); OK(vkQueueSubmit(queue, 1, &s, fence)); OK(vkWaitForFences(dev, 1, &fence, 1, UINT64_MAX));
}

// GPU seconds of one dispatch, by its own clock
static double dispatch(VkPipeline p, uint32_t loops, uint32_t groups)
{
    struct { uint32_t loops; float k; } push = {loops, 0.0001f}; uint64_t t[2];
    begin(); vkCmdResetQueryPool(cmd, queries, 0, 2);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, p); vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, 1, &set, 0, NULL);
    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, 8, &push);
    vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, 0);
    if (groups) vkCmdDispatch(cmd, groups < 1024 ? groups : 1024, groups < 1024 ? 1 : groups / 1024, 1);
    vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, 1);
    run(); OK(vkGetQueryPoolResults(dev, queries, 0, 2, sizeof t, t, 8, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT));
    return (t[1] - t[0]) * tick;
}

int main(int argc, char **argv)
{
    double limit = argc > 1 ? atof(argv[1]) : 0.7;
    setvbuf(stdout, NULL, _IOLBF, 0);
    void *lib = dlopen("libvulkan.so.1", RTLD_NOW); if (!lib) lib = dlopen("libvulkan.so", RTLD_NOW);
    if (!lib) { puts(dlerror()); return 1; }
    PFN_vkGetInstanceProcAddr get = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr"); PFN_vkCreateInstance create = (PFN_vkCreateInstance)get(NULL, "vkCreateInstance");
    VkInstance inst; VkApplicationInfo app = {VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1}; VkInstanceCreateInfo ic = {VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app};
    OK(create(&ic, NULL, &inst));
#define LOAD(f) vk##f = (PFN_vk##f)get(inst, "vk" #f);
    FUNCTIONS(LOAD)
    uint32_t n = 1; vkEnumeratePhysicalDevices(inst, &n, &gpu);
    VkPhysicalDeviceDriverProperties driver = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES}; VkPhysicalDeviceSubgroupProperties sub = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES, &driver};
    VkPhysicalDeviceProperties2 props = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &sub}; vkGetPhysicalDeviceProperties2(gpu, &props);
    uint32_t ne = 0; PFN_vkEnumerateDeviceExtensionProperties list = (PFN_vkEnumerateDeviceExtensionProperties)get(inst, "vkEnumerateDeviceExtensionProperties"); list(gpu, NULL, &ne, NULL);
    VkExtensionProperties *es = malloc(ne * sizeof *es); list(gpu, NULL, &ne, es);
    for (uint32_t i = 0; i < ne; i++) if (strstr(es[i].extensionName, "cooperative") || strstr(es[i].extensionName, "integer_dot") || strstr(es[i].extensionName, "QCOM_image_processing")) printf("# has %s\n", es[i].extensionName);
    printf("# %s, %s, %s, subgroups of %u\n", props.properties.deviceName, driver.driverName, driver.driverInfo, sub.subgroupSize); tick = props.properties.limits.timestampPeriod * 1e-9;
    float one = 1; VkDeviceQueueCreateInfo qc = {VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex = 0, .queueCount = 1, .pQueuePriorities = &one};
    const char *ext[] = {"VK_KHR_shader_float16_int8"}; VkPhysicalDeviceShaderFloat16Int8Features half = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES, .shaderFloat16 = 1};
    VkDeviceCreateInfo dc = {VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, &half, .queueCreateInfoCount = 1, .pQueueCreateInfos = &qc, .enabledExtensionCount = 1, .ppEnabledExtensionNames = ext};
    OK(vkCreateDevice(gpu, &dc, NULL, &dev)); vkGetDeviceQueue(dev, 0, 0, &queue);
    VkCommandPool pool; VkCommandPoolCreateInfo pc = {VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT}; OK(vkCreateCommandPool(dev, &pc, NULL, &pool));
    VkCommandBufferAllocateInfo ca = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = pool, .commandBufferCount = 1}; OK(vkAllocateCommandBuffers(dev, &ca, &cmd));
    VkFenceCreateInfo fc = {VK_STRUCTURE_TYPE_FENCE_CREATE_INFO}; OK(vkCreateFence(dev, &fc, NULL, &fence));
    VkQueryPoolCreateInfo qp = {VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO, .queryType = VK_QUERY_TYPE_TIMESTAMP, .queryCount = 2}; OK(vkCreateQueryPool(dev, &qp, NULL, &queries));

    VkBuffer a = buffer(), b = buffer(); VkImage img; VkMemoryRequirements m;
    VkImageCreateInfo im = {VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM, .extent = {1024, 1024, 1}, .mipLevels = 1, .arrayLayers = 1, .samples = 1,
        .usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT};
    OK(vkCreateImage(dev, &im, NULL, &img)); vkGetImageMemoryRequirements(dev, img, &m); OK(vkBindImageMemory(dev, img, memory(m), 0));
    VkImageSubresourceRange all = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}; VkImageView view; VkSampler sampler;
    VkImageViewCreateInfo iv = {VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = im.format, .subresourceRange = all}; OK(vkCreateImageView(dev, &iv, NULL, &view));
    VkSamplerCreateInfo sc = {VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .magFilter = VK_FILTER_LINEAR, .minFilter = VK_FILTER_LINEAR}; OK(vkCreateSampler(dev, &sc, NULL, &sampler));
    VkDescriptorSetLayoutBinding lb[3] = {{0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT}, {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT}, {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT}};
    VkDescriptorSetLayout sl; VkDescriptorSetLayoutCreateInfo slc = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, .bindingCount = 3, .pBindings = lb}; OK(vkCreateDescriptorSetLayout(dev, &slc, NULL, &sl));
    VkPushConstantRange pr = {VK_SHADER_STAGE_COMPUTE_BIT, 0, 8}; VkPipelineLayoutCreateInfo pl = {VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &sl, .pushConstantRangeCount = 1, .pPushConstantRanges = &pr};
    OK(vkCreatePipelineLayout(dev, &pl, NULL, &layout));
    VkDescriptorPoolSize ps[2] = {{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 2}, {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1}}; VkDescriptorPool dp; VkDescriptorPoolCreateInfo dpc = {VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, .maxSets = 1, .poolSizeCount = 2, .pPoolSizes = ps};
    OK(vkCreateDescriptorPool(dev, &dpc, NULL, &dp)); VkDescriptorSetAllocateInfo sa = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, .descriptorPool = dp, .descriptorSetCount = 1, .pSetLayouts = &sl}; OK(vkAllocateDescriptorSets(dev, &sa, &set));
    VkDescriptorBufferInfo bi[2] = {{a, 0, VK_WHOLE_SIZE}, {b, 0, VK_WHOLE_SIZE}}; VkDescriptorImageInfo ii = {sampler, view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkWriteDescriptorSet w[3] = {{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set, .dstBinding = 0, .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = bi},
        {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set, .dstBinding = 1, .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = bi + 1},
        {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set, .dstBinding = 2, .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, .pImageInfo = &ii}};
    vkUpdateDescriptorSets(dev, 3, w, 0, NULL);
    VkImageMemoryBarrier ib = {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .image = img, .subresourceRange = all};
    begin(); vkCmdFillBuffer(cmd, a, 0, VK_WHOLE_SIZE, 0x3f000000); vkCmdFillBuffer(cmd, b, 0, VK_WHOLE_SIZE, 0); vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &ib);
    VkClearColorValue grey = {{.3f, .5f, .7f, 1}}; vkCmdClearColorImage(cmd, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &grey, 1, &all);
    ib.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT; ib.dstAccessMask = VK_ACCESS_SHADER_READ_BIT; ib.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL; ib.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, NULL, 0, NULL, 1, &ib); run();

    static const struct { const char *name, *unit; double each; const uint32_t *code; size_t size; } tests[] = {
#define SPV(n) spv##n, sizeof spv##n
        {"float32", "GFLOPS", 128, SPV(0)}, {"float16", "GFLOPS", 128, SPV(1)}, {"registers", "GFLOPS", 192, SPV(2)}, {"int32", "GOPS", 96, SPV(3)}, {"functions", "Gop/s", 48, SPV(4)},
        {"memory", "GB/s", 32, SPV(5)}, {"texture", "Gsample/s", 16, SPV(6)}, {"shared", "Gstep/s", 1, SPV(7)}};
    for (unsigned i = 0; i < sizeof tests / sizeof *tests && !(argc > 2); i++) {      // a second argument: only the last two parts
        VkShaderModule sm; VkShaderModuleCreateInfo smc = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = tests[i].size, .pCode = tests[i].code}; OK(vkCreateShaderModule(dev, &smc, NULL, &sm));
        VkComputePipelineCreateInfo cp = {VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO, .stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_COMPUTE_BIT, .module = sm, .pName = "main"}, .layout = layout};
        VkPipeline p; double t = now(); OK(vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &cp, NULL, &p)); double compile = now() - t;
        const int mem = tests[i].code == spv5; const uint32_t groups = (mem ? MEM : N) / 64; uint32_t loops = 1;
        if (!mem) while (dispatch(p, loops, groups) < 0.015 && loops < 1 << 20) loops *= 2;     // long enough to fill the GPU, short enough for the screen
        double spent = 0, best = 1e9, start = now(); int runs = 0;
        while (now() - start < limit) { double s = dispatch(p, loops, groups); spent += s; runs++; if (s < best) best = s; }
        double work = groups * 64. * loops * tests[i].each * 1e-9;
        printf("%-10s %9.2f %-9s best %9.2f   busy %3.0f %%   compiled in %.0f ms\n", tests[i].name, work * runs / spent, tests[i].unit, work / best, 100 * spent / (now() - start), compile * 1e3);
        if (!i) { double s = now(); int k = 0; while (now() - s < limit / 2) dispatch(p, 1, 1), k++; printf("%-10s %9.0f per second\n", "submits", k / (now() - s)); }
    }

    // Work that comes in bits, as from a program that shows pictures: does the GPU get up to speed? The same dispatch after pauses of 0, 4, 16 and 50 ms.
    VkShaderModule sm; VkShaderModuleCreateInfo smc = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = sizeof spv4, .pCode = spv4}; OK(vkCreateShaderModule(dev, &smc, NULL, &sm));
    VkComputePipelineCreateInfo cp = {VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO, .stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_COMPUTE_BIT, .module = sm, .pName = "main"}, .layout = layout};
    VkPipeline p; OK(vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &cp, NULL, &p));
    for (int pause = 0; pause <= 50; pause = pause ? pause == 16 ? 50 : pause * 4 : 4) {
        double gpu_time = 0, wall = 0; int k = 0; struct timespec nap = {0, pause * 1000000};
        for (double s = now(); now() - s < 2 * limit; k++) { if (pause) nanosleep(&nap, NULL); double t = now(); gpu_time += dispatch(p, 8, N / 64); wall += now() - t; }
        printf("bits, %2d ms between: %5.2f ms on the GPU, %5.2f ms until known\n", pause, gpu_time / k * 1e3, wall / k * 1e3);
    }
    // Memory that the CPU sees too
    VkPhysicalDeviceMemoryProperties mp; vkGetPhysicalDeviceMemoryProperties(gpu, &mp); char *own = malloc(MEM * 16); memset(own, 1, MEM * 16);
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
        VkMemoryPropertyFlags f = mp.memoryTypes[i].propertyFlags; if (!(f & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) || f & ~15u) continue;
        VkDeviceMemory dm; char *there; VkMemoryAllocateInfo ai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = MEM * 16ull, .memoryTypeIndex = i};
        double t0 = now(); if (vkAllocateMemory(dev, &ai, NULL, &dm) || vkMapMemory(dev, dm, 0, VK_WHOLE_SIZE, 0, (void **)&there)) continue;
        double t1 = now(), in = 1e9, out = 1e9; memset(there, 0, MEM * 16); double t2 = now();
        for (int k = 0; k < 4; k++) { double t = now(); memcpy(there, own, MEM * 16); double u = now(); memcpy(own, there, MEM * 16); double v = now(); if (u - t < in) in = u - t; if (v - u < out) out = v - u; }
        printf("memory type %u (%s%s%s): 64 MB made in %.1f ms, first touch %.1f ms, write %.1f GB/s, read %.1f GB/s\n", i, f & 1 ? "gpu " : "", f & 4 ? "coherent " : "", f & 8 ? "cached" : "", (t1 - t0) * 1e3, (t2 - t1) * 1e3, MEM * 16e-9 / in, MEM * 16e-9 / out);
    }
    return 0;
}
