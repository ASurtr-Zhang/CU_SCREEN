################################################################################
# MRS Version: 3.0.0
# Automatically-generated file. Do not edit!
################################################################################

# Add inputs and outputs from these tool invocations to the build variables 
C_SRCS += \
../User/animation.c \
../User/battery.c \
../User/ble_gatt.c \
../User/ble_protocol.c \
../User/crc32.c \
../User/debug.c \
../User/df_selftest.c \
../User/signal_boost.c \
../User/display.c \
../User/flash_w25q64.c \
../User/main.c \
../User/md5.c \
../User/ota.c \
../User/pairing.c 

C_DEPS += \
./User/animation.d \
./User/battery.d \
./User/ble_gatt.d \
./User/ble_protocol.d \
./User/crc32.d \
./User/debug.d \
./User/df_selftest.d \
./User/signal_boost.d \
./User/display.d \
./User/flash_w25q64.d \
./User/main.d \
./User/md5.d \
./User/ota.d \
./User/pairing.d 

OBJS += \
./User/animation.o \
./User/battery.o \
./User/ble_gatt.o \
./User/ble_protocol.o \
./User/crc32.o \
./User/debug.o \
./User/df_selftest.o \
./User/signal_boost.o \
./User/display.o \
./User/flash_w25q64.o \
./User/main.o \
./User/md5.o \
./User/ota.o \
./User/pairing.o 

DIR_OBJS += \
./User/*.o \

DIR_DEPS += \
./User/*.d \

DIR_EXPANDS += \
./User/*.253r.expand \


# Each subdirectory must supply rules for building sources it contributes
User/%.o: ../User/%.c $(FLAGS_C_FILE)
	@	riscv-wch-elf-gcc -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -flto -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -DDEBUG=0 -DBLE_MEMHEAP_SIZE=8192 -DBLE_BUFF_MAX_LEN=516 -DBLE_BUFF_NUM=8 -DBLE_TX_NUM_EVENT=1 -DBLE_TX_POWER=LL_TX_PWR_0_DBM -DPERIPHERAL_MAX_CONNECTION=1 -DCENTRAL_MAX_CONNECTION=0 -DBLE_SNV=TRUE -DBLE_SNV_ADDR=0x1000 -DBLE_SNV_BLOCK=256 -DBLE_SNV_NUM=1 -DBLE_MAC=FALSE -DHAL_SLEEP=FALSE -DDCDC_ENABLE=FALSE -DTEM_SAMPLE=FALSE -DBLE_CALIBRATION_ENABLE=TRUE -DBLE_CALIBRATION_PERIOD=120000 -DCLK_OSC32K=1 -DINT_SOFT=1 -I"../StdPeriphDriver/inc" -I"../RVMSIS" -I"../HAL/include" -I"../LIB" -I"../User" -I"../Ld" -std=gnu99 -MMD -MP -MF"$(@:%.o=%.d)" -MT"$(@)" -c -o "$@" "$<"

