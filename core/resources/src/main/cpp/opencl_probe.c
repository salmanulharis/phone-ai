// Verifies that OpenCL actually works (not just that libOpenCL.so exists) by dlopen-ing the
// vendor ICD, enumerating platforms/GPU devices and reading the device name. No OpenCL headers
// are needed: the few entry points are declared here with their spec-defined signatures.
#include <jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <string.h>
#include <stdio.h>

typedef int32_t cl_int;
typedef uint32_t cl_uint;
typedef uint64_t cl_bitfield;
typedef void *cl_platform_id;
typedef void *cl_device_id;

#define CL_SUCCESS 0
#define CL_DEVICE_TYPE_GPU (1 << 2)
#define CL_DEVICE_NAME 0x102B
#define CL_DEVICE_VERSION 0x102F

typedef cl_int (*GetPlatformIDs)(cl_uint, cl_platform_id *, cl_uint *);
typedef cl_int (*GetDeviceIDs)(cl_platform_id, cl_bitfield, cl_uint, cl_device_id *, cl_uint *);
typedef cl_int (*GetDeviceInfo)(cl_device_id, cl_uint, size_t, void *, size_t *);

static const char *kCandidates[] = {
    "libOpenCL.so", "/vendor/lib64/libOpenCL.so", "/system/vendor/lib64/libOpenCL.so",
    "/vendor/lib64/egl/libGLES_mali.so", NULL,
};

/** Returns "<device name> | <version>" or null when OpenCL is unusable. */
JNIEXPORT jstring JNICALL
Java_com_techbysh_phonebuddy_core_resources_OpenClProbe_nativeProbe(JNIEnv *env, jclass clazz) {
    (void) clazz;
    for (int i = 0; kCandidates[i]; i++) {
        void *h = dlopen(kCandidates[i], RTLD_NOW | RTLD_LOCAL);
        if (!h) continue;
        GetPlatformIDs getPlatforms = (GetPlatformIDs) dlsym(h, "clGetPlatformIDs");
        GetDeviceIDs getDevices = (GetDeviceIDs) dlsym(h, "clGetDeviceIDs");
        GetDeviceInfo getInfo = (GetDeviceInfo) dlsym(h, "clGetDeviceInfo");
        if (!getPlatforms || !getDevices || !getInfo) { dlclose(h); continue; }
        cl_platform_id platforms[4];
        cl_uint np = 0;
        if (getPlatforms(4, platforms, &np) != CL_SUCCESS || np == 0) { dlclose(h); continue; }
        for (cl_uint p = 0; p < np && p < 4; p++) {
            cl_device_id dev;
            cl_uint nd = 0;
            if (getDevices(platforms[p], CL_DEVICE_TYPE_GPU, 1, &dev, &nd) != CL_SUCCESS || nd == 0) continue;
            char name[128] = {0}, ver[128] = {0}, out[260];
            getInfo(dev, CL_DEVICE_NAME, sizeof(name) - 1, name, NULL);
            getInfo(dev, CL_DEVICE_VERSION, sizeof(ver) - 1, ver, NULL);
            snprintf(out, sizeof(out), "%s | %s", name, ver);
            // Keep the library loaded: some ICDs crash when unloaded after use.
            return (*env)->NewStringUTF(env, out);
        }
        dlclose(h);
    }
    return NULL;
}
