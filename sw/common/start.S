.section .text.init, "ax"
.globl _start
.globl pass
.globl fail

_start:
    csrr a0, mhartid

    /* Per-hart 8 KiB stack: sp = _stack_top - (hartid * 8192) */
    la   sp, _stack_top
    slli t0, a0, 13
    sub  sp, sp, t0

    /* Hart 0 zeroes .bss and releases secondary harts */
    bnez a0, wait_bss

    la   t1, __bss_start
    la   t2, __bss_end
1:
    bgeu t1, t2, 2f
    sw   zero, 0(t1)
    addi t1, t1, 4
    j    1b
2:
    fence rw, rw
    la   t1, _boot_bss_done
    li   t2, 1
    sw   t2, 0(t1)
    fence rw, rw
    j    enter_c

wait_bss:
    la   t1, _boot_bss_done
3:
    lw   t2, 0(t1)
    beqz t2, 3b
    fence rw, rw

enter_c:
    /* a0 still holds mhartid */
    call main_hart
    bnez a0, fail

pass:
    j    pass

fail:
    j    fail

/* Put boot flag in .data (non-zero section, never cleared by .bss loop) */
.section .data
.align 6
.globl _boot_bss_done
_boot_bss_done:
    .word 0
