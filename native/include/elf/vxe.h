#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Opaque handle to a parsed ELF64 image. The handle borrows the bytes passed to vxe_parse_image
 * and any debug image later passed to vxe_add_symtab; free it before those buffers go away.
 */
void *vxe_parse_image(const void *data, size_t len);
int vxe_add_symtab(void *image, const void *data, size_t len);
uint64_t vxe_symbol_offset(const void *image, const char *name, size_t name_len);
uint64_t vxe_prefix_offset(const void *image, const char *prefix, size_t prefix_len);
uint64_t vxe_bias(const void *image);
void vxe_free_image(void *image);

#ifdef __cplusplus
}  // extern "C"
#endif
