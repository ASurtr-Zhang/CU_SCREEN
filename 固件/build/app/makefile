################################################################################
# MRS Version: 3.0.0
# Automatically-generated file. Do not edit!
################################################################################
-include ../makefile.init

RM := rm -rf
FLAGS_C :=  -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -flto -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -DDEBUG=0 -DBLE_MEMHEAP_SIZE=8192 -DBLE_BUFF_MAX_LEN=516 -DBLE_BUFF_NUM=8 -DBLE_TX_NUM_EVENT=1 -DBLE_TX_POWER=LL_TX_PWR_0_DBM -DPERIPHERAL_MAX_CONNECTION=1 -DCENTRAL_MAX_CONNECTION=0 -DBLE_SNV=TRUE -DBLE_SNV_ADDR=0x1000 -DBLE_SNV_BLOCK=256 -DBLE_SNV_NUM=1 -DBLE_MAC=FALSE -DHAL_SLEEP=FALSE -DDCDC_ENABLE=FALSE -DTEM_SAMPLE=FALSE -DBLE_CALIBRATION_ENABLE=TRUE -DBLE_CALIBRATION_PERIOD=120000 -DCLK_OSC32K=1 -DINT_SOFT=1 -I"../StdPeriphDriver/inc" -I"../RVMSIS" -I"../HAL/include" -I"../LIB" -I"../User" -I"../Ld" -std=gnu99
FLAGS_C_FILE := .compile_c_flags

FLAGS_CPP :=  -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -flto -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -std=gnu++11 -fabi-version=0
FLAGS_CPP_FILE := .compile_cpp_flags

FLAGS_ASM :=  -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -flto -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -x assembler-with-cpp
FLAGS_ASM_FILE := .compile_asm_flags

FLAGS_LD:=  -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -flto -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -T "../Ld/Link.ld" -nostartfiles -Xlinker --gc-sections -L".." -L"..\LIB" -L"..\StdPeriphDriver" -Xlinker --print-memory-usage -Wl,-Map,"CUSO4_CH586M.map" --specs=nano.specs --specs=nosys.specs
FLAGS_LD_FILE := .ld_flags

$(FLAGS_C_FILE): FORCE
	@echo '$(FLAGS_C)' | cmp -s - $@ || echo '$(FLAGS_C)' > $@
$(FLAGS_CPP_FILE): FORCE
	@echo '$(FLAGS_CPP)' | cmp -s - $@ || echo '$(FLAGS_CPP)' > $@
$(FLAGS_ASM_FILE): FORCE
	@echo '$(FLAGS_ASM)' | cmp -s - $@ || echo '$(FLAGS_ASM)' > $@
$(FLAGS_LD_FILE): FORCE
	@echo '$(FLAGS_LD)' | cmp -s - $@ || echo '$(FLAGS_LD)' > $@
.PHONY: FORCE
FORCE:

# All of the sources participating in the build are defined here
-include sources.mk
-include User/subdir.mk
-include StdPeriphDriver/subdir.mk
-include Startup/subdir.mk
-include LIB/subdir.mk
-include HAL/subdir.mk
-include objects.mk

ifneq ($(MAKECMDGOALS),clean)
ifneq ($(strip $(S_DEPS)),)
-include $(S_DEPS)
endif
ifneq ($(strip $(S_UPPER_DEPS)),)
-include $(S_UPPER_DEPS)
endif
ifneq ($(strip $(ASM_DEPS)),)
-include $(ASM_DEPS)
endif
ifneq ($(strip $(ASM_UPPER_DEPS)),)
-include $(ASM_UPPER_DEPS)
endif
ifneq ($(strip $(C_DEPS)),)
-include $(C_DEPS)
endif
endif

-include ../makefile.defs

SOURCES_LIST := .sources_list
$(SOURCES_LIST): FORCE
	@echo '$(C_SRCS) $(CPP_SRCS) $(S_UPPER_SRCS)' | tr ' ' '\n' | sort > $@.tmp
	@cmp -s $@.tmp $@ || mv $@.tmp $@
	@rm -f $@.tmp

LD_SCRIPTS := ../Ld/Link.ld

# Add inputs and outputs from these tool invocations to the build variables 
SECONDARY_FLASH += \
CUSO4_CH586M.hex \

SECONDARY_LIST += \
CUSO4_CH586M.lst \

SECONDARY_SIZE += \
CUSO4_CH586M.siz \


# All Target
all: 
	$(MAKE) --no-print-directory main-build 

main-build: CUSO4_CH586M.elf secondary-outputs

# Tool invocations
CUSO4_CH586M.elf: $(OBJS) $(USER_OBJS_ESCAPE) $(SOURCES_LIST) $(FLAGS_LD_FILE) $(LD_SCRIPTS)
	@	riscv-wch-elf-gcc -march=rv32imc_zba_zbb_zbc_zbs_xw -mabi=ilp32 -mcmodel=medany -msmall-data-limit=8 -mno-save-restore -fmax-errors=20 -Os -fmessage-length=0 -fsigned-char -ffunction-sections -fdata-sections -fno-common --param=highcode-gen-section-name=1 -g -T "../Ld/Link.ld" -nostartfiles -Xlinker --gc-sections -L".." -L"..\LIB" -L"..\StdPeriphDriver" -Xlinker --print-memory-usage -Wl,-Map,"CUSO4_CH586M.map" -flto --specs=nano.specs --specs=nosys.specs -o "CUSO4_CH586M.elf" $(OBJS) $(LIBS)
CUSO4_CH586M.hex: CUSO4_CH586M.elf
	@	riscv-wch-elf-objcopy -O ihex "CUSO4_CH586M.elf" "CUSO4_CH586M.hex"
CUSO4_CH586M.lst: CUSO4_CH586M.elf
	@	riscv-wch-elf-objdump --source --all-headers --demangle -M xw --line-numbers --wide "CUSO4_CH586M.elf" > "CUSO4_CH586M.lst"
CUSO4_CH586M.siz: CUSO4_CH586M.elf
	riscv-wch-elf-size --format=berkeley "CUSO4_CH586M.elf"

# Other Targets
clean:
	-$(RM) $(DIR_OBJS) $(SECONDARY_FLASH)$(SECONDARY_LIST)$(SECONDARY_SIZE) CUSO4_CH586M.elf
	-$(RM) $(DIR_EXPANDS) $(CALLGRAPH_DOT)
	-$(RM) $(DIR_DEPS)
	-$(RM) $(FLAGS_C_FILE) $(FLAGS_CPP_FILE) $(FLAGS_ASM_FILE) $(FLAGS_LD_FILE) $(SOURCES_LIST)
secondary-outputs: $(SECONDARY_FLASH) $(SECONDARY_LIST) $(SECONDARY_SIZE)

.PHONY: all clean dependents

-include ../makefile.targets