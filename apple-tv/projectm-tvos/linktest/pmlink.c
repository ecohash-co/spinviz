#include <stdio.h>
#include <projectM-4/projectM.h>
int main(void) {
    int major=0, minor=0, patch=0;
    projectm_get_version_components(&major, &minor, &patch);
    printf("linked libprojectM %d.%d.%d on tvOS\n", major, minor, patch);
    /* reference create/destroy too so more of the API must resolve */
    (void)&projectm_create;
    (void)&projectm_destroy;
    return 0;
}
