#pragma once

#include <stdint.h>

#define OGREMAGI_SIM_PUTC_ADDR  0x10000000UL
#define OGREMAGI_SIM_PUTHEX     0x10000008UL
#define OGREMAGI_SIM_PUTDEC     0x10000060UL
#define OGREMAGI_CLINT_MTIME_LO 0x1001BFF8UL
#define OGREMAGI_CLINT_MTIME_HI 0x1001BFFCUL

static inline void mmio_write32(uintptr_t addr, uint32_t val) {
  *(volatile uint32_t *)addr = val;
}

static inline uint32_t mmio_read32(uintptr_t addr) {
  return *(volatile uint32_t *)addr;
}

static inline uint32_t read_mhartid(void) {
  uint32_t id;
  __asm__ volatile("csrr %0, mhartid" : "=r"(id));
  return id;
}

static inline uint64_t clint_time(void) {
  uint32_t hi0, lo, hi1;
  do {
    hi0 = mmio_read32(OGREMAGI_CLINT_MTIME_HI);
    lo  = mmio_read32(OGREMAGI_CLINT_MTIME_LO);
    hi1 = mmio_read32(OGREMAGI_CLINT_MTIME_HI);
  } while (hi0 != hi1);
  return ((uint64_t)hi1 << 32) | lo;
}

static inline void fence_rw(void) {
  __asm__ volatile("fence rw, rw" ::: "memory");
}

static inline uint32_t atomic_add_u32(volatile uint32_t *ptr, uint32_t val) {
  uint32_t old;
  __asm__ volatile("amoadd.w.aqrl %0, %2, (%1)"
                   : "=r"(old)
                   : "r"(ptr), "r"(val)
                   : "memory");
  return old;
}

static inline uint32_t atomic_swap_u32(volatile uint32_t *ptr, uint32_t val) {
  uint32_t old;
  __asm__ volatile("amoswap.w.aqrl %0, %2, (%1)"
                   : "=r"(old)
                   : "r"(ptr), "r"(val)
                   : "memory");
  return old;
}

static inline void spin_lock(volatile uint32_t *lock) {
  while (atomic_swap_u32(lock, 1u) != 0u) {
    while (*lock != 0u) {
    }
  }
}

static inline void spin_unlock(volatile uint32_t *lock) {
  __asm__ volatile("amoswap.w.rl zero, zero, (%0)" :: "r"(lock) : "memory");
}

static inline void sim_putc(char c) {
  mmio_write32(OGREMAGI_SIM_PUTC_ADDR, (uint32_t)(uint8_t)c);
}

static inline void sim_puts(const char *s) {
  while (*s) {
    sim_putc(*s++);
  }
}

static inline void sim_putdec(uint32_t v) {
  mmio_write32(OGREMAGI_SIM_PUTDEC, v);
}

static inline void sim_puthex(uint32_t v) {
  mmio_write32(OGREMAGI_SIM_PUTHEX, v);
}
