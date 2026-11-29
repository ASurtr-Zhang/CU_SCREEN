################################################################################
# MRS Version: 3.0.0
# Automatically-generated file. Do not edit!
################################################################################

# Add inputs and outputs from these tool invocations to the build variables 
C_SRCS += \
../StdPeriphDriver/CH58x_adc.c \
../StdPeriphDriver/CH58x_argb.c \
../StdPeriphDriver/CH58x_clk.c \
../StdPeriphDriver/CH58x_ecc.c \
../StdPeriphDriver/CH58x_enc.c \
../StdPeriphDriver/CH58x_flash.c \
../StdPeriphDriver/CH58x_gpio.c \
../StdPeriphDriver/CH58x_i2c.c \
../StdPeriphDriver/CH58x_lcd.c \
../StdPeriphDriver/CH58x_led.c \
../StdPeriphDriver/CH58x_pwm.c \
../StdPeriphDriver/CH58x_pwr.c \
../StdPeriphDriver/CH58x_qspi.c \
../StdPeriphDriver/CH58x_spi0.c \
../StdPeriphDriver/CH58x_spi1.c \
../StdPeriphDriver/CH58x_sys.c \
../StdPeriphDriver/CH58x_timer0.c \
../StdPeriphDriver/CH58x_timer1.c \
../StdPeriphDriver/CH58x_timer2.c \
../StdPeriphDriver/CH58x_timer3.c \
../StdPeriphDriver/CH58x_uart0.c \
../StdPeriphDriver/CH58x_uart1.c \
../StdPeriphDriver/CH58x_uart2.c \
../StdPeriphDriver/CH58x_uart3.c 

C_DEPS += \
./StdPeriphDriver/CH58x_adc.d \
./StdPeriphDriver/CH58x_argb.d \
./StdPeriphDriver/CH58x_clk.d \
./StdPeriphDriver/CH58x_ecc.d \
./StdPeriphDriver/CH58x_enc.d \
./StdPeriphDriver/CH58x_flash.d \
./StdPeriphDriver/CH58x_gpio.d \
./StdPeriphDriver/CH58x_i2c.d \
./StdPeriphDriver/CH58x_lcd.d \
./StdPeriphDriver/CH58x_led.d \
./StdPeriphDriver/CH58x_pwm.d \
./StdPeriphDriver/CH58x_pwr.d \
./StdPeriphDriver/CH58x_qspi.d \
./StdPeriphDriver/CH58x_spi0.d \
./StdPeriphDriver/CH58x_spi1.d \
./StdPeriphDriver/CH58x_sys.d \
./StdPeriphDriver/CH58x_timer0.d \
./StdPeriphDriver/CH58x_timer1.d \
./StdPeriphDriver/CH58x_timer2.d \
./StdPeriphDriver/CH58x_timer3.d \
./StdPeriphDriver/CH58x_uart0.d \
./StdPeriphDriver/CH58x_uart1.d \
./StdPeriphDriver/CH58x_uart2.d \
./StdPeriphDriver/CH58x_uart3.d 

OBJS += \
./StdPeriphDriver/CH58x_adc.o \
./StdPeriphDriver/CH58x_argb.o \
./StdPeriphDriver/CH58x_clk.o \
./StdPeriphDriver/CH58x_ecc.o \
./StdPeriphDriver/CH58x_enc.o \
./StdPeriphDriver/CH58x_flash.o \
./StdPeriphDriver/CH58x_gpio.o \
./StdPeriphDriver/CH58x_i2c.o \
./StdPeriphDriver/CH58x_lcd.o \
./StdPeriphDriver/CH58x_led.o \
./StdPeriphDriver/CH58x_pwm.o \
./StdPeriphDriver/CH58x_pwr.o \
./StdPeriphDriver/CH58x_qspi.o \
./StdPeriphDriver/CH58x_spi0.o \
./StdPeriphDriver/CH58x_spi1.o \
./StdPeriphDriver/CH58x_sys.o \
./StdPeriphDriver/CH58x_timer0.o \
./StdPeriphDriver/CH58x_timer1.o \
./StdPeriphDriver/CH58x_timer2.o \
./StdPeriphDriver/CH58x_timer3.o \
./StdPeriphDriver/CH58x_uart0.o \
./StdPeriphDriver/CH58x_uart1.o \
./StdPeriphDriver/CH58x_uart2.o \
./StdPeriphDriver/CH58x_uart3.o 

DIR_OBJS += \
./StdPeriphDriver/*.o \

DIR_DEPS += \
./StdPeriphDriver/*.d \

DIR_EXPANDS += \
./StdPeriphDriver/*.253r.expand \


# Each subdirectory must supply rules for building sources it contributes
StdPeriphDriver/%.o: ../StdPeriphDriver/%.c $(FLAGS_C_FILE)
	@	riscv-wch-elf-gcc -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -flto -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -DDEBUG=0 -DBLE_MEMHEAP_SIZE=8192 -DBLE_BUFF_MAX_LEN=516 -DBLE_BUFF_NUM=8 -DBLE_TX_NUM_EVENT=1 -DBLE_TX_POWER=LL_TX_PWR_0_DBM -DPERIPHERAL_MAX_CONNECTION=1 -DCENTRAL_MAX_CONNECTION=0 -DBLE_SNV=TRUE -DBLE_SNV_ADDR=0x1000 -DBLE_SNV_BLOCK=256 -DBLE_SNV_NUM=1 -DBLE_MAC=FALSE -DHAL_SLEEP=FALSE -DDCDC_ENABLE=FALSE -DTEM_SAMPLE=FALSE -DBLE_CALIBRATION_ENABLE=TRUE -DBLE_CALIBRATION_PERIOD=120000 -DCLK_OSC32K=1 -DINT_SOFT=1 -I"../StdPeriphDriver/inc" -I"../RVMSIS" -I"../HAL/include" -I"../LIB" -I"../User" -I"../Ld" -std=gnu99 -MMD -MP -MF"$(@:%.o=%.d)" -MT"$(@)" -c -o "$@" "$<"

