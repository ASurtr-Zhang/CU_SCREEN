################################################################################
# CH586M 常驻 bootloader (0x0000~0x3FFF) —— 独立于 MRS 的 obj/ 应用构建
#
# 用法:  tools\build_boot.bat          构建
#        tools\build_boot.bat clean    清理后重建
#
# 只链接 bootloader 真正需要的源文件:
#   Startup/startup_CH587.S        启动/向量/段搬运 (与应用同一份)
#   Boot/boot_main.c               入口/跳转/无固件页
#   Boot/boot_ota.c                安装状态机 (备份/擦写/回读/COMMITTED)
#   User/display.c                 LCD 点屏 (仅 LCD_* / 字库)
#   User/flash_w25q64.c            QSPI 外置 Flash
#   User/crc32.c / User/debug.c    CRC32 / SysTick 延时
#   StdPeriphDriver/CH58x_{sys,clk,gpio,spi1,qspi,flash,timer0}.c
#
# ⚠ 不链接 CH58xBLE、HAL、animaion/ble_protocol —— bootloader 不允许依赖
#   应用侧协议栈, 否则 16KB 装不下, 也会把 bootloader 与应用耦合死。
# ⚠ 链接脚本是 Ld/BootLink.ld (ORIGIN=0x0, LENGTH=16K), 不是 Ld/Link.ld。
################################################################################

RM       := rm -rf
CC       := riscv-wch-elf-gcc
OBJCOPY  := riscv-wch-elf-objcopy
SIZE     := riscv-wch-elf-size

CFLAGS := -march=rv32imc -mabi=ilp32 -mcmodel=medany \
 -DBOOT_BUILD=1          -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os \
          -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections \
          -fno-common --param=highcode-gen-section-name=1 -g -flto \
          -DDEBUG=0 -DCLK_OSC32K=1 -DINT_SOFT=1 -DBOOT_NO_MCPY \
          -I"../StdPeriphDriver/inc" -I"../RVMSIS" -I"../HAL/include" \
          -I"../LIB" -I"../User" -I"../Ld" -I"../Boot" \
          -std=gnu99

LDFLAGS := -march=rv32imc -mabi=ilp32 -mcmodel=medany \
           -msmall-data-limit=8 -mno-save-restore -Os -flto \
           -nostartfiles -Xlinker --gc-sections \
           -T "../Ld/BootLink.ld" \
           -Wl,-Map="CUSO4_CH586M_boot.map" \
           -Wl,--print-memory-usage \
           --specs=nano.specs --specs=nosys.specs

SRCS := startup_CH587.S \
        boot_main.c boot_ota.c \
        display.c flash_w25q64.c crc32.c debug.c \
        CH58x_sys.c CH58x_clk.c CH58x_gpio.c CH58x_spi1.c \
        CH58x_qspi.c CH58x_flash.c CH58x_timer0.c CH58x_adc.c

vpath %.c ../Boot ../User ../StdPeriphDriver
vpath %.S ../Startup

OBJS := $(patsubst %.S,obj/%.o,$(patsubst %.c,obj/%.o,$(SRCS)))
DEPS := $(OBJS:.o=.d)

.PHONY: all clean

all: CUSO4_CH586M_boot.hex

obj:
	mkdir -p obj

obj/%.o: %.c | obj
	$(CC) $(CFLAGS) -MMD -MP -MF"$(@:%.o=%.d)" -MT"$@" -c -o "$@" "$<"

obj/%.o: %.S | obj
	$(CC) $(CFLAGS) -MMD -MP -MF"$(@:%.o=%.d)" -MT"$@" -c -o "$@" "$<"

CUSO4_CH586M_boot.elf: $(OBJS) ../Ld/BootLink.ld
	$(CC) $(CFLAGS) $(LDFLAGS) -o "$@" $(OBJS)
	$(SIZE) --format=berkeley "$@"

CUSO4_CH586M_boot.hex: CUSO4_CH586M_boot.elf
	$(OBJCOPY) -O ihex "$<" "$@"

clean:
	-$(RM) obj CUSO4_CH586M_boot.elf CUSO4_CH586M_boot.hex \
	       CUSO4_CH586M_boot.map CUSO4_CH586M_boot.lst

-include $(DEPS)
