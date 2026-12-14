/*
 * guard_main.c —— guard_run 的命令行驱动（只在开发机/CI 自检用，不进 App）
 *
 * 用法：guard_main <so> <guard> <workdir> <out.zip> [-v]
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int meow_guard_decrypt(const char *so_path, const char *guard_path, const char *workdir,
                       const char *out, char *err, size_t errlen, int verbose);

int main(int argc, char **argv)
{
    if (argc < 5) {
        fprintf(stderr, "usage: %s <so> <guard> <workdir> <out.zip> [-v]\n", argv[0]);
        return 2;
    }
    int verbose = (argc > 5 && strcmp(argv[5], "-v") == 0) ? 1 : 0;
    char err[512];
    int rc = meow_guard_decrypt(argv[1], argv[2], argv[3], argv[4], err, sizeof(err), verbose);
    if (rc != 0) {
        fprintf(stderr, "FAIL rc=%d err=%s\n", rc, err);
        return 1;
    }
    printf("OK out=%s\n", argv[4]);
    return 0;
}
