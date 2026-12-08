#include "ogremagi.h"

#define NUM_HARTS 2

/* Print lock so hart0 (Big) and hart1 (Little) never interleave console output */
static volatile uint32_t g_print_lock __attribute__((aligned(64))) = 0;

/* Sense-reversing 2-hart barrier */
static volatile uint32_t g_bar_count __attribute__((aligned(64))) = 0;
static volatile uint32_t g_bar_sense __attribute__((aligned(64))) = 0;

static void barrier_sync(uint32_t *local_sense) {
  uint32_t target = (*local_sense == 0u) ? 1u : 0u;
  *local_sense = target;
  fence_rw();
  if (atomic_add_u32(&g_bar_count, 1u) == (NUM_HARTS - 1u)) {
    g_bar_count = 0u;
    fence_rw();
    g_bar_sense = target;
  } else {
    while (g_bar_sense != target) {
    }
  }
  fence_rw();
}

static void log_line(const char *msg) {
  spin_lock(&g_print_lock);
  sim_puts(msg);
  sim_putc('\n');
  spin_unlock(&g_print_lock);
}

static void log_kv(const char *prefix, uint32_t val, const char *suffix) {
  spin_lock(&g_print_lock);
  sim_puts(prefix);
  sim_putdec(val);
  sim_puts(suffix);
  sim_putc('\n');
  spin_unlock(&g_print_lock);
}

/* ============================================================================
 * Test 1: Cache-Coherent Ping-Pong (NO manual cache flush!)
 * BigCore writes payload -> sets turn=1 -> LittleCore validates & transforms -> sets turn=0
 * ============================================================================ */
#define PINGPONG_ROUNDS 128u

static volatile uint32_t g_pp_turn    __attribute__((aligned(64))) = 0;
static volatile uint32_t g_pp_payload __attribute__((aligned(64))) = 0;

static int test_pingpong(uint32_t hartid, uint32_t *sense) {
  if (hartid == 0u) {
    uint64_t t0 = clint_time();
    for (uint32_t r = 1u; r <= PINGPONG_ROUNDS; ++r) {
      uint32_t seed = (r * 0x9E3779B1u) ^ 0xA5A55A5Au;
      g_pp_payload = seed;
      fence_rw();
      g_pp_turn = 1u;

      while (g_pp_turn != 0u) {
      }
      fence_rw();
      uint32_t expected = seed ^ 0x13579BDFu;
      if (g_pp_payload != expected) {
        log_line("[FAIL] Test1 Ping-Pong mismatch on BigCore!");
        return 1;
      }
    }
    uint64_t dt = clint_time() - t0;
    log_kv("[PASS] Test1 Ping-Pong (128 rounds, 0 flush) cycles = ", (uint32_t)dt, "");
  } else {
    for (uint32_t r = 1u; r <= PINGPONG_ROUNDS; ++r) {
      while (g_pp_turn != 1u) {
      }
      fence_rw();
      uint32_t v = g_pp_payload;
      uint32_t expected_in = (r * 0x9E3779B1u) ^ 0xA5A55A5Au;
      if (v != expected_in) {
        log_line("[FAIL] Test1 Ping-Pong mismatch on LittleCore!");
        return 1;
      }
      g_pp_payload = v ^ 0x13579BDFu;
      fence_rw();
      g_pp_turn = 0u;
    }
  }
  barrier_sync(sense);
  return 0;
}

/* ============================================================================
 * Test 2: RVA Atomic Contention Stress
 * Both cores hammer the exact same shared counter via amoadd.w.aqrl
 * ============================================================================ */
#define ATOMIC_ITERS 1000u

static volatile uint32_t g_amo_counter __attribute__((aligned(64))) = 0;

static int test_atomic_stress(uint32_t hartid, uint32_t *sense) {
  uint64_t t0 = clint_time();
  for (uint32_t i = 0u; i < ATOMIC_ITERS; ++i) {
    atomic_add_u32(&g_amo_counter, 1u);
  }
  barrier_sync(sense);
  uint64_t dt = clint_time() - t0;

  uint32_t final_val = g_amo_counter;
  if (final_val != NUM_HARTS * ATOMIC_ITERS) {
    if (hartid == 0u) {
      log_kv("[FAIL] Test2 RVA AMO expected 2000, got ", final_val, "");
    }
    return 1;
  }
  if (hartid == 0u) {
    log_kv("[PASS] Test2 RVA AMO stress (2000 updates) cycles = ", (uint32_t)dt, "");
  }
  barrier_sync(sense);
  return 0;
}

/* ============================================================================
 * Test 3: Same-Cacheline False Sharing & Multi-Cacheline Dirty Migration
 * Hart0 updates word[0], Hart1 updates word[1] inside EACH of 16 64B lines concurrently!
 * ============================================================================ */
#define FS_LINES 16u
#define FS_ITERS 64u

typedef struct __attribute__((aligned(64))) {
  volatile uint32_t big_word;
  volatile uint32_t little_word;
  uint32_t pad[14];
} cacheline_pair_t;

static cacheline_pair_t g_fs_lines[FS_LINES];

static int test_false_sharing(uint32_t hartid, uint32_t *sense) {
  uint64_t t0 = clint_time();
  for (uint32_t it = 0u; it < FS_ITERS; ++it) {
    for (uint32_t ln = 0u; ln < FS_LINES; ++ln) {
      if (hartid == 0u) {
        g_fs_lines[ln].big_word += (ln + 1u);
      } else {
        g_fs_lines[ln].little_word += (ln + 3u);
      }
    }
  }
  barrier_sync(sense);
  uint64_t dt = clint_time() - t0;

  if (hartid == 0u) {
    for (uint32_t ln = 0u; ln < FS_LINES; ++ln) {
      uint32_t exp_big    = FS_ITERS * (ln + 1u);
      uint32_t exp_little = FS_ITERS * (ln + 3u);
      if (g_fs_lines[ln].big_word != exp_big || g_fs_lines[ln].little_word != exp_little) {
        log_kv("[FAIL] Test3 False-sharing corruption on line ", ln, "");
        return 1;
      }
    }
    log_kv("[PASS] Test3 False-sharing (16 lines x 64 iters) cycles = ", (uint32_t)dt, "");
  }
  barrier_sync(sense);
  return 0;
}

/* ============================================================================
 * Test 4: Lock-Free SPSC Ring Buffer IPC (Brain -> Cerebellum command frames)
 * ============================================================================ */
#define RING_SIZE   8u
#define RING_MASK   (RING_SIZE - 1u)
#define IPC_FRAMES  64u

typedef struct __attribute__((aligned(64))) {
  uint32_t seq;
  uint32_t cmd[4];
  uint32_t checksum;
} ipc_frame_t;

static ipc_frame_t       g_ring[RING_SIZE];
static volatile uint32_t g_ring_head __attribute__((aligned(64))) = 0; /* Written by Big */
static volatile uint32_t g_ring_tail __attribute__((aligned(64))) = 0; /* Written by Little */

static int test_ring_ipc(uint32_t hartid, uint32_t *sense) {
  uint64_t t0 = clint_time();

  if (hartid == 0u) {
    for (uint32_t f = 0u; f < IPC_FRAMES; ++f) {
      while ((g_ring_head - g_ring_tail) >= RING_SIZE) {
      }
      uint32_t idx = g_ring_head & RING_MASK;
      uint32_t c0 = f * 3u + 1u;
      uint32_t c1 = f * 5u + 7u;
      uint32_t c2 = f ^ 0xCAFE0000u;
      uint32_t c3 = ~f;
      g_ring[idx].seq      = f;
      g_ring[idx].cmd[0]   = c0;
      g_ring[idx].cmd[1]   = c1;
      g_ring[idx].cmd[2]   = c2;
      g_ring[idx].cmd[3]   = c3;
      g_ring[idx].checksum = f ^ c0 ^ c1 ^ c2 ^ c3;
      fence_rw();
      g_ring_head = g_ring_head + 1u;
    }
  } else {
    for (uint32_t f = 0u; f < IPC_FRAMES; ++f) {
      while (g_ring_head == g_ring_tail) {
      }
      fence_rw();
      uint32_t idx = g_ring_tail & RING_MASK;
      uint32_t seq = g_ring[idx].seq;
      uint32_t c0  = g_ring[idx].cmd[0];
      uint32_t c1  = g_ring[idx].cmd[1];
      uint32_t c2  = g_ring[idx].cmd[2];
      uint32_t c3  = g_ring[idx].cmd[3];
      uint32_t sum = g_ring[idx].checksum;
      if (seq != f || sum != (seq ^ c0 ^ c1 ^ c2 ^ c3)) {
        log_kv("[FAIL] Test4 IPC Ring frame corruption at seq ", f, "");
        return 1;
      }
      fence_rw();
      g_ring_tail = g_ring_tail + 1u;
    }
  }

  barrier_sync(sense);
  uint64_t dt = clint_time() - t0;
  if (hartid == 0u) {
    log_kv("[PASS] Test4 Brain->Cerebellum IPC (64 frames) cycles = ", (uint32_t)dt, "");
  }
  barrier_sync(sense);
  return 0;
}

int main_hart(uint32_t hartid) {
  uint32_t local_sense = 0u;

  if (hartid == 0u) {
    log_line("=== OgreMagi Dual-Core Coherency & IPC Test (Big hart0 + Little hart1) ===");
  }
  barrier_sync(&local_sense);

  if (test_pingpong(hartid, &local_sense) != 0) return 1;
  if (test_atomic_stress(hartid, &local_sense) != 0) return 2;
  if (test_false_sharing(hartid, &local_sense) != 0) return 3;
  if (test_ring_ipc(hartid, &local_sense) != 0) return 4;

  if (hartid == 0u) {
    log_line("=== ALL 4 DUAL-CORE COHERENCY TESTS PASSED ===");
  }
  barrier_sync(&local_sense);
  return 0;
}
