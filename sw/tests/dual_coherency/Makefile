RISCV_PREFIX ?= riscv64-unknown-elf-
CC           := $(RISCV_PREFIX)gcc
OBJDUMP      := $(RISCV_PREFIX)objdump

COMMON_DIR   := ../../common
BUILD_DIR    := ../../build
TARGET       := $(BUILD_DIR)/dual_coherency.elf

CFLAGS := -march=rv32imac_zicsr_zifencei -mabi=ilp32 \
          -O2 -Wall -Wextra -ffreestanding -nostdlib -nostartfiles \
          -mcmodel=medlow -I$(COMMON_DIR)
LDFLAGS := -T $(COMMON_DIR)/link.ld -nostdlib -nostartfiles

SRCS := $(COMMON_DIR)/start.S main.c

.PHONY: all clean dump

all: $(TARGET)

$(TARGET): $(SRCS) $(COMMON_DIR)/link.ld $(COMMON_DIR)/ogremagi.h
	@mkdir -p $(BUILD_DIR)
	$(CC) $(CFLAGS) $(LDFLAGS) $(SRCS) -o $@

dump: $(TARGET)
	$(OBJDUMP) -d $(TARGET) > $(BUILD_DIR)/dual_coherency.dis

clean:
	rm -f $(TARGET) $(BUILD_DIR)/dual_coherency.dis
