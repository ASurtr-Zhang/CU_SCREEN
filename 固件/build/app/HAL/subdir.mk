################################################################################
# MRS Version: 3.0.0
# Automatically-generated file. Do not edit!
################################################################################

# Add inputs and outputs from these tool invocations to the build variables 
C_SRCS += \
../HAL/MCU.c \
../HAL/RTC.c \
../HAL/SLEEP.c 

C_DEPS += \
./HAL/MCU.d \
./HAL/RTC.d \
./HAL/SLEEP.d 

OBJS += \
./HAL/MCU.o \
./HAL/RTC.o \
./HAL/SLEEP.o 

DIR_OBJS += \
./HAL/*.o \

DIR_DEPS += \
./HAL/*.d \

DIR_EXPANDS += \
./HAL/*.253r.expand \


# Each subdirectory must supply rules for building sources it contributes
HAL/%.o: ../HAL/%.c $(FLAGS_C_FILE)
	@	riscv-wch-elf-gcc -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -flto -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -DDEBUG=0 -DBLE_MEMHEAP_SIZE=8192 -DBLE_BUFF_MAX_LEN=516 -DBLE_BUFF_NUM=8 -DBLE_TX_NUM_EVENT=1 -DBLE_TX_POWER=LL_TX_PWR_0_DBM -DPERIPHERAL_MAX_CONNECTION=1 -DCENTRAL_MAX_CONNECTION=0 -DBLE_SNV=TRUE -DBLE_SNV_ADDR=0x1000 -DBLE_SNV_BLOCK=256 -DBLE_SNV_NUM=1 -DBLE_MAC=FALSE -DHAL_SLEEP=FALSE -DDCDC_ENABLE=FALSE -DTEM_SAMPLE=FALSE -DBLE_CALIBRATION_ENABLE=TRUE -DBLE_CALIBRATION_PERIOD=120000 -DCLK_OSC32K=1 -DINT_SOFT=1 -I"../StdPeriphDriver/inc" -I"../RVMSIS" -I"../HAL/include" -I"../LIB" -I"../User" -I"../Ld" -std=gnu99 -MMD -MP -MF"$(@:%.o=%.d)" -MT"$(@)" -c -o "$@" "$<"

