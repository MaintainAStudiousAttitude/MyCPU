# 编译裸机测试程序
# 产物：dhrystone.elf（给 Spike）、dhrystone.bin（给 Verilator 外壳）

CC       := riscv64-unknown-elf-gcc
LD       := riscv64-unknown-elf-ld
OBJCOPY  := riscv64-unknown-elf-objcopy
OBJDUMP  := riscv64-unknown-elf-objdump

CFLAGS   := -march=rv64i -mabi=lp64 -O2 -nostdlib -ffreestanding
LDFLAGS  := -T link.ld -nostdlib

TARGET   := dhrystone
ELF      := $(TARGET).elf
BIN      := $(TARGET).bin
ASM      := $(TARGET).asm

SRCS     := crt0.S main.c

all: $(ELF) $(BIN) $(ASM)

$(ELF): $(SRCS) link.ld
	$(CC) $(CFLAGS) $(LDFLAGS) -o $(ELF) $(SRCS)

$(BIN): $(ELF)
	$(OBJCOPY) -O binary $(ELF) $(BIN)

$(ASM): $(ELF)
	$(OBJDUMP) -d $(ELF) > $(ASM)

clean:
	rm -f $(ELF) $(BIN) $(ASM)

.PHONY: all clean
