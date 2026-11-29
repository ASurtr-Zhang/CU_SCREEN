#include "flash_w25q64.h"

/* [BRING-UP DFM] forward declarations of new DFM API (defined at end of file) */
W25_Status_t W25_Init(void);
void W25_DetectSize(void);
uint32_t W25_ReadJEDEC_ID(void);
void W25_EnableQuadMode(void);
W25_Status_t W25_WaitForBsy(void);
W25_Status_t W25_Unlock(void);
void W25_Read(uint32_t addr, uint8_t *buf, uint32_t len);
void W25_ReadFast(uint32_t addr, uint8_t *buf, uint32_t len);
void W25_ReadQuad(uint32_t addr, uint8_t *buf, uint32_t len);
void W25_ReadDMA_Start(uint32_t addr, uint8_t *buf, uint32_t len);
void W25_ReadDMA_Wait(void);
/* [PERF] async DFM read (QSPI DMA) used to overlap W25 reads with decoding.
 * Start() launches the transfer; Wait() blocks and extracts odd bytes. */
int W25_DFM_PrefetchStart(uint32_t addr, uint32_t n);
int W25_DFM_PrefetchWait(uint8_t *out, uint32_t skip, uint32_t want);
W25_Status_t W25_Write(uint32_t addr, const uint8_t *buf, uint32_t len);
W25_Status_t W25_WriteWithRetry(uint32_t addr, const uint8_t *buf, uint32_t len, uint8_t retry);
W25_Status_t W25_WriteNoErase(uint32_t addr, const uint8_t *buf, uint32_t len);
W25_Status_t W25_PageProgram(uint32_t addr, const uint8_t *data, uint16_t len);
W25_Status_t W25_SectorErase(uint32_t addr);
W25_Status_t W25_BlockErase64K(uint32_t addr);
W25_Status_t W25_EraseArea(uint32_t start_addr, uint32_t end_addr);
W25_Status_t W25_EraseAreaWithRetry(uint32_t start_addr, uint32_t end_addr, uint8_t retry);
W25_Status_t W25_Verify(uint32_t addr, const uint8_t *buf, uint32_t len);

/*===========================================================================
 * 杩愯鏃跺嚑浣?(鐢?W25_DetectSize() 鎸?JEDEC ID 鍐欏叆)
 *
 *   W25Q64  (0xEF4017,  8MB) : 3 瀛楄妭鍦板潃, QSPI DCR.FSIZE = 22, 鐢ㄦ埛鍖?7MB  (V4.5.0 璧? 鏃у彛寰?5MB)
 *   W25Q256 (0xEF4019, 32MB) : **4 瀛楄妭鍦板潃**, FSIZE = 24, 鐢ㄦ埛鍖?31MB (V4.5.0 璧? 鏃у彛寰?29MB)
 *                              (W25Q256JV 鏁版嵁鎵嬪唽: 涓婄數 ADP=0 鈫?3 瀛楄妭妯″紡,
 *                               蹇呴』鍙?B7h 杩涘叆 4 瀛楄妭鍦板潃妯″紡骞剁敤 SR3.ADS 鏍￠獙)
 *===========================================================================*/
uint8_t  g_flash_addr_bytes = 3;                          /* 3=24bit 鍦板潃, 4=32bit 鍦板潃 */
uint8_t  g_flash_cap_code   = SN_FLASH_FLAG_8MB;          /* 涓?SN 鍨嬪彿浣嶈涔変竴鑷?*/
uint32_t g_flash_total_size = FLASH_TOTAL_SIZE_8MB;
uint32_t g_flash_user_end   = FLASH_USER_END_8MB;
uint32_t g_flash_user_size  = FLASH_USER_END_8MB - FLASH_USER_START + 1;

/* R3-F (R3-A #9): 鍒濆鍖栫粨鏋?鈥斺€?1 = GPIO/QSPI/澶嶄綅/QE 鍏ㄩ儴鍦ㄨ秴鏃跺唴瀹屾垚銆? * 鐢ㄩ€斿彧鏈?闄嶇骇鍚姩鏃剁粰鍑烘槑纭師鍥?(app 鑷椤?/ bootloader 鏃犲浐浠堕〉);
 * 杩愯鏈熷啓澶辫触浠嶇敱 W25_Status_t 杩斿洖鍊艰〃杈? 涓嶅鐢ㄨ繖涓爣蹇椼€?*/
uint8_t  g_w25_init_ok = 0u;

/* 鏈涓婄數鏄惁鍙戠敓杩?QSPI 绛夊緟瓒呮椂 (鍒濆鍖?杩愯鏈熼€氱敤, 鍙涓嶆竻)銆? * W25_Init() 鐢ㄥ畠鍒ゆ柇 QE 鍐欏叆闃舵鏄惁鏈夎秴鏃躲€?*/
static uint8_t s_qspi_fault = 0u;

/* 鎴鏃堕棿鍒ゆ柇: t0 = SYS_GetSysTickCnt() 蹇収銆傝繑鍥?1 = 宸茶秴鏃躲€? * 鐢?32 浣嶆湁绗﹀彿宸? 璺?286s 璁℃暟鍥炵粫浠嶆纭€?*/
static uint8_t W25_Timeout(uint32_t t0, uint32_t ms)
{
    return ((int32_t)(SYS_GetSysTickCnt() - t0) >= (int32_t)SYS_TICKS(ms)) ? 1u : 0u;
}

/* 浣庡眰鍘熻鐨勫墠鍚戝０鏄?(瀹氫箟鍦ㄤ笅闈?浣庡眰 QSPI 鍘熻"涓€鑺? */
static void QSPI_WaitIdle(void);

/* QSPI 鍛戒护鐨勫湴鍧€瀹藉害: 璺熼殢褰撳墠鍣ㄤ欢 */
static uint32_t W25_ADSize(void)
{
    return (g_flash_addr_bytes == 4) ? QSPI_ComConfig_ADSize_32bit
                                     : QSPI_ComConfig_ADSize_24bit;
}

/* 杩愯鏈熸敼 QSPI DCR 鐨?FSIZE 鍩?(bits[20:16] = "瀹归噺 = 2^(FSIZE+1)")
 * 鎵嬪唽: 浠呭彲鍦?RB_QSPI_BUSY=0 鏃朵慨鏀?*/
static void W25_SetFSize(uint32_t fsize)
{
    QSPI_WaitIdle();
    QSPI1->DCR = (QSPI1->DCR & ~QSPI_DCR_FSIZE) | ((fsize << 16) & QSPI_DCR_FSIZE);
}

/*===========================================================================
 * 浣庡眰 QSPI 鍘熻
 *
 * 璇存槑: CH58x 鐨?QSPI 鏄?闂存帴妯″紡"鎺у埗鍣? 姣忔潯鍛戒护閮借閲嶆柊閰嶇疆 CCR 骞?Start銆? *       寮曡剼鍦?QSPI_Init() 涔嬪墠鐢?W25_Init() 鎸夌‖浠跺浐瀹氬姛鑳介厤濂姐€? *===========================================================================*/

static void QSPI_Send(const uint8_t *pBuffer, uint32_t len)
{
    uint32_t i = 0;
    uint32_t t0 = SYS_GetSysTickCnt();

    while (i < len) {
        if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
            QSPI_SendData8(QSPI1, pBuffer[i]);
            i++;
        } else if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            /* R3-F: 鎺у埗鍣?鎬荤嚎寮傚父鏃朵笉鍐嶆绛? 缃晠闅滄爣蹇? 鐢辫皟鐢ㄦ柟
             * 鐨勭瓑寰?鍥炶鏍￠獙鎶婂畠鍙樻垚鏄庣‘鐨勫け璐ヨ繑鍥炲€笺€?*/
            s_qspi_fault = 1u;
            return;
        }
    }
}

static void QSPI_Receive(uint8_t *pBuffer, uint32_t len)
{
    uint32_t i = 0;
    uint32_t t0 = SYS_GetSysTickCnt();

    while (i < len) {
        if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
            pBuffer[i] = QSPI_ReceiveData8(QSPI1);
            i++;
        } else if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            s_qspi_fault = 1u;
            return;
        }
    }
}

static void QSPI_WaitIdle(void)
{
    uint32_t t0 = SYS_GetSysTickCnt();

    while (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_IDLE) == RESET) {
        if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            s_qspi_fault = 1u;
            return;
        }
    }
}

static void QSPI_WaitTC(void)
{
    uint32_t t0 = SYS_GetSysTickCnt();

    while (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_TC) == RESET) {
        if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            s_qspi_fault = 1u;
            return;
        }
    }
}

/* 绛変竴涓帴鏀跺瓧鑺?(FT 鏍囧織)銆傝繑鍥?0 = 瓒呮椂, 璋冪敤鏂规寜"璇诲埌 0xFF"澶勭悊銆?*/
static uint8_t QSPI_WaitRX(void)
{
    uint32_t t0 = SYS_GetSysTickCnt();

    while (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT) == RESET) {
        if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            s_qspi_fault = 1u;
            return 0u;
        }
    }
    return 1u;
}

static void QSPI_ClearFT_TC(void)
{
    QSPI_ClearFlag(QSPI1, QSPI_FLAG_FT);
    QSPI_ClearFlag(QSPI1, QSPI_FLAG_TC);
}

/*---------------------------------------------------------------------------
 * 瀹夊叏璁剧疆鏁版嵁闀垮害
 *
 * 鈿?闄烽槺: SDK 鐨?QSPI_SetDataLength() 鍐呴儴鍐欑殑鏄?`DLR = len - 1`, 鍥犳
 *   QSPI_SetDataLength(0) 浼氭妸 DLR 鍐欐垚 0xFFFFFFFF (鏃犵鍙蜂笅婧?銆傚畼鏂逛緥绋? *   渚濊禆 "DMode = NoData 鏃剁‖浠跺拷鐣?DLR" 杩欎竴鏈枃妗ｅ寲琛屼负; 杩欓噷闀垮害涓?0 鏃? *   鐩存帴鍐?DLR = 0, 涓嶄緷璧栬琛屼负銆? *---------------------------------------------------------------------------*/
static void QSPI_SetLen(uint32_t len)
{
    if (len == 0) {
        QSPI1->DLR = 0;
    } else {
        QSPI_SetDataLength(QSPI1, len);
    }
}

/* 鍙戜竴鏉℃棤鍦板潃/鏃犳暟鎹殑鍗曞瓧鑺傚懡浠?(WREN / 澶嶄綅 / EN4B 绛? */
static void QSPI_WriteCmd(uint8_t cmd)
{
    QSPI_ComConfig_InitTypeDef cfg;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_NoData;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = cmd;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetLen(0);
    QSPI_Start(QSPI1);
    QSPI_WaitTC();
    QSPI_ClearFT_TC();
}

/* 鍙戜竴鏉?鍛戒护 + 鍦板潃"鐨勬棤鏁版嵁鍛戒护 (鎵囧尯/鍧楁摝闄? */
static void QSPI_CmdWithAddress(uint8_t cmd, uint32_t addr)
{
    QSPI_ComConfig_InitTypeDef cfg;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_1Line;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_NoData;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = cmd;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetAddress(QSPI1, addr);
    QSPI_SetLen(0);
    QSPI_Start(QSPI1);
    QSPI_WaitTC();
    QSPI_ClearFT_TC();
}

/*---------------------------------------------------------------------------
 * 璇荤姸鎬佸瘎瀛樺櫒 1 (05h) 鈥斺€?W25_WaitBusy / W25_Unlock / W25_EnableQuadMode 浣跨敤
 *---------------------------------------------------------------------------*/
static uint8_t W25_ReadSR1(void)
{
    QSPI_ComConfig_InitTypeDef cfg;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_READ_STATUS1;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetLen(1);
    QSPI_Start(QSPI1);

    if (!QSPI_WaitRX()) {
        QSPI_ClearFT_TC();
        return 0xFFu;                 /* 瓒呮椂: 杩斿洖"鍏?1", 鐢变笂灞傝秴鏃?鏍￠獙澶辫触鍏滃簳 */
    }
    {
        uint8_t sr = (uint8_t)QSPI_ReceiveData8(QSPI1);
        QSPI_ClearFT_TC();
        return sr;
    }
}

/*---------------------------------------------------------------------------
 * 璇荤姸鎬佸瘎瀛樺櫒 2 (35h) 鈥斺€?鍙湁 W25_EnableQuadMode() 鐢ㄥ畠璇?QE 浣? *---------------------------------------------------------------------------*/
static uint8_t W25_ReadSR2(void)
{
    QSPI_ComConfig_InitTypeDef cfg;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_READ_STATUS2;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetLen(1);
    QSPI_Start(QSPI1);

    if (!QSPI_WaitRX()) {
        QSPI_ClearFT_TC();
        return 0xFFu;                 /* 瓒呮椂: 杩斿洖"鍏?1", 鐢变笂灞傝秴鏃?鏍￠獙澶辫触鍏滃簳 */
    }
    {
        uint8_t sr = (uint8_t)QSPI_ReceiveData8(QSPI1);
        QSPI_ClearFT_TC();
        return sr;
    }
}

/*---------------------------------------------------------------------------
 * 璇荤姸鎬佸瘎瀛樺櫒 3 (15h) 鈥斺€?32MB 鍣ㄤ欢鐢ㄥ畠纭鏄惁宸茶繘鍏?4 瀛楄妭鍦板潃妯″紡 (ADS 浣?
 *---------------------------------------------------------------------------*/
static uint8_t W25_ReadSR3(void)
{
    QSPI_ComConfig_InitTypeDef cfg;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_READ_STATUS3;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetLen(1);
    QSPI_Start(QSPI1);

    if (!QSPI_WaitRX()) {
        QSPI_ClearFT_TC();
        return 0xFFu;                 /* 瓒呮椂: 杩斿洖"鍏?1", 鐢变笂灞傝秴鏃?鏍￠獙澶辫触鍏滃簳 */
    }
    {
        uint8_t sr = (uint8_t)QSPI_ReceiveData8(QSPI1);
        QSPI_ClearFT_TC();
        return sr;
    }
}

/*===========================================================================
 * 鏈枃浠跺唴閮ㄥ嚱鏁扮殑鍓嶇疆澹版槑
 *
 * 杩欎簺鍑芥暟鐩镐簰璋冪敤涓斿畾涔夐『搴忓湪鍚?(渚嬪 W25_WriteSR() 瑕佸厛鍙戝啓浣胯兘銆佸啀绛?BUSY),
 * 鍏ㄩ儴鏀剁獎涓?static 涔嬪悗蹇呴』鍦ㄩ娆′娇鐢ㄥ墠澹版槑, 鍚﹀垯 C99 浼氭寜闅愬紡澹版槑缂栬瘧鎶ラ敊銆? *===========================================================================*/
static void         W25_WriteEnable(void);
static W25_Status_t W25_WaitBusy(void);
static W25_Status_t W25_Unlock_Legacy(void);
static W25_Status_t W25_PageProgram_Legacy(uint32_t addr, const uint8_t *buf, uint16_t len);
static W25_Status_t W25_WriteNoErase_Legacy(uint32_t addr, const uint8_t *buf, uint32_t len);
static W25_Status_t W25_Verify_Legacy(uint32_t addr, const uint8_t *buf, uint32_t len);

/* 鍐欑姸鎬佸瘎瀛樺櫒 1/2 (01h) 鈥斺€?鍙敱 W25_Unlock / W25_EnableQuadMode 璋冪敤 */
static W25_Status_t W25_WriteSR(uint8_t sr1, uint8_t sr2)
{
    QSPI_ComConfig_InitTypeDef cfg;
    uint8_t both[2];

    W25_WriteEnable();

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Write;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_WRITE_STATUS;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetLen(2);
    QSPI_Start(QSPI1);

    both[0] = sr1;
    both[1] = sr2;
    QSPI_Send(both, 2);
    QSPI_ClearFT_TC();

    return W25_WaitBusy();
}

/*===========================================================================
 * 鑷姩杞绛夊緟 WIP(BUSY) 娓呴浂
 *===========================================================================*/
W25_Status_t W25_WaitForBsy_Legacy(void)
{
    QSPI_ComConfig_InitTypeDef cfg;
    uint32_t t0;

    t0 = SYS_GetSysTickCnt();
    while (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_BUSY) == SET) {
        if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            s_qspi_fault = 1u;
            return W25_ERR_TIMEOUT;
        }
    }

    QSPI_SetLen(0x00);
    QSPI_AutoPollingMode_Config(QSPI1, 0x0000, 0x01, QSPI_PMM_AND);
    QSPI_AutoPollingModeStopCmd(QSPI1, ENABLE);
    QSPI_AutoPollingMode_SetInterval(QSPI1, 2500);

    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Auto_Polling;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_Ins         = W25_CMD_READ_STATUS1;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);

    QSPI_SetLen(1);
    QSPI_Start(QSPI1);

    t0 = SYS_GetSysTickCnt();
    while (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_SM) == RESET) {
        if (W25_Timeout(t0, W25_BUSY_OP_MS)) {
            QSPI_ClearFT_TC();
            s_qspi_fault = 1u;
            return W25_ERR_TIMEOUT;
        }
        IWDG_FEED();
    }
    QSPI_ClearFlag(QSPI1, QSPI_FLAG_SM);
    QSPI_ClearFT_TC();
    return W25_OK;
}

/*===========================================================================
 * GPIO + QSPI 鍒濆鍖? *===========================================================================*/
W25_Status_t W25_Init_Legacy(void)
{
    QSPI_InitTypeDef init;
    uint32_t t0;

    s_qspi_fault   = 0u;
    g_w25_init_ok  = 0u;

    /*---------------------------------------------------------------------------
     * 寮曡剼閰嶇疆 鈥斺€?渚濇嵁 CH587/CH586 鏁版嵁鎵嬪唽 琛?7-8 (QSPI)
     *
     *   淇″彿      鎵嬪唽瑕佹眰鐨?GPIO 閰嶇疆
     *   QSCK      澶嶇敤鎺ㄦ尳杈撳嚭
     *   QSCS      澶嶇敤鎺ㄦ尳杈撳嚭
     *   QSIOX[3:0] 澶嶇敤鎺ㄦ尳杈撳嚭     鈫?鏁版嵁绾夸篃鏄?*杈撳嚭**, 涓嶆槸杈撳叆!
     *
     * 鎵嬪唽 搂7.3 / 琛?7-1 鐨?GPIO 璇箟 (鏁版嵁鎵嬪唽 R32_Px_DIR / R32_Px_PU /
     * R32_Px_PD_DRV 瀵勫瓨鍣ㄨ鏄?:
     *   DIR=1 鈫?杈撳嚭妯″紡, PD_DRV 閫夋嫨 5mA/20mA 椹卞姩鑳藉姏
     *   DIR=0 鈫?杈撳叆妯″紡, PU / PD_DRV 閫夋嫨涓婃媺 / 涓嬫媺
     * 鎵€浠?澶嶇敤鎺ㄦ尳杈撳嚭" = DIR=1 涓斾笉浣胯兘涓婁笅鎷? 瀵瑰簲 SDK 鐨?     * GPIO_ModeOut_PP_5mA (GPIOA/B/C_ModeCfg 浼氭竻 PU 涓?PD_DRV 鍐嶇疆 DIR)銆?     *
     * 鈿?娉ㄦ剰: WCH 瀹樻柟 EXAM/QSPI 渚嬬▼鎶?SIO0-3 閰嶆垚 GPIO_ModeIN_PU, 涓?     *   鏈姱鐗囨墜鍐岃〃 7-8 鐩稿弽銆傝繖閲屼互鎵嬪唽涓哄噯 鈥斺€?鍏牴绾垮叏閮ㄩ厤鎴愭帹鎸借緭鍑恒€?     *   QSPI 澶栬鍦ㄦ敹鍙戞椂鑷鎺ョ SIO 鏂瑰悜, GPIO 鍙渶涓嶈涓婁笅鎷夈€佷笉闃荤椹卞姩銆?     *
     * 鈿?QSCS 鐢?QSPI 澶栬鑷姩鎺у埗: 鍥犳浠ｇ爜閲屾病鏈?鎵嬪姩鎷変綆/鎷夐珮鐗囬€?鐨勮鍙?
     *   閰嶇疆鎴愭帹鎸借緭鍑哄悗缃珮 (绌洪棽鎬? 鍗冲彲, 涓嶉渶瑕?W25_CS_LOW 涔嬬被鐨勫畯銆?     *---------------------------------------------------------------------------*/
    GPIOB_ModeCfg(W25_SCK_PORT_PIN, GPIO_ModeOut_PP_5mA);   /* QSCK   */
    GPIOB_ModeCfg(W25_CS_PORT_PIN,  GPIO_ModeOut_PP_5mA);   /* QSCS   */
    GPIOB_ModeCfg(W25_IO0_PORT_PIN, GPIO_ModeOut_PP_5mA);   /* QSIOX0 */
    GPIOB_ModeCfg(W25_IO1_PORT_PIN, GPIO_ModeOut_PP_5mA);   /* QSIOX1 */
    GPIOB_ModeCfg(W25_IO2_PORT_PIN, GPIO_ModeOut_PP_5mA);   /* QSIOX2 */
    GPIOB_ModeCfg(W25_IO3_PORT_PIN, GPIO_ModeOut_PP_5mA);   /* QSIOX3 */
    W25_CS_HIGH();

    /* --- QSPI1 鎺у埗鍣?--- */
    memset(&init, 0, sizeof(init));
    init.QSPI_Prescaler = W25_QSPI_PRESCALER;
    init.QSPI_CKMode    = QSPI_CKMode_Mode0;
    init.QSPI_CSHTime   = QSPI_CSHTime_8Cycle;
    init.QSPI_FSize     = W25_QSPI_FSIZE_8MB;   /* 鍒濆鎸?8MB; 32MB 鍣ㄤ欢鍦?DetectSize 閲屾敼鍐?*/
    init.QSPI_FSelect   = QSPI_FSelect_1;
    init.QSPI_DFlash    = QSPI_DFlash_Disable;
    QSPI_Init(QSPI1, &init);
    QSPI_SetFIFOThreshold(QSPI1, 10);

    /* QSPI_Cmd 鍦?CH58x_qspi.c 涓畾涔?*/
    QSPI_Cmd(QSPI1, ENABLE);

    /* 澶嶄綅 Flash: 66h + 99h, 绛夊緟鍐呴儴澶嶄綅瀹屾垚銆?     * 鈿?杩欓噷**涓嶈兘**璋冪敤 W25_WaitForBsy() 鈥斺€?瀹冧細鎶?QSPI 鍒囧埌鑷姩杞妯″紡,
     *   鑰屾鏃舵湰鍑芥暟杩樺湪 QSPI 鍒濆鍖栭樁娈? 鐩存帴璇荤姸鎬佸瘎瀛樺櫒绛?BUSY 娓呴浂鏇寸ǔ濡?
     *   涓斾笉渚濊禆鑷姩杞妯″紡娈嬬暀鐘舵€併€?*/
    QSPI_WriteCmd(W25_CMD_ENABLE_RESET);
    QSPI_WriteCmd(W25_CMD_RESET);
    Delay_Us(100);

    /* R3-F: 鍘熶负 `while((W25_ReadSR1() & BUSY) != 0);` 鈥斺€?澶栭儴 Flash 鍗?BUSY
     * (鍣ㄤ欢缂洪櫡/鎺夌數姝ｅソ鍙戠敓鍦ㄦ摝鍐欎腑/SPI 琚媺楂? 鏃朵笂鐢垫案涔呴粦灞忋€傛敼涓烘寜
     * W25_RESET_READY_MS(500ms) 灏侀《, 姣忚疆鍠傜嫍; 瓒呮椂灏辫繑鍥為敊璇璋冪敤鏂归檷绾?     * 鍚姩(app 缁х画鐐瑰睆/寮€ BLE; bootloader 璧?淇濇寔鏃у浐浠?鏃犲浐浠舵彁绀?)銆?*/
    t0 = SYS_GetSysTickCnt();
    while ((W25_ReadSR1() & W25_SR1_BUSY) != 0) {
        if (W25_Timeout(t0, W25_RESET_READY_MS)) {
            s_qspi_fault = 1u;
            return W25_ERR_TIMEOUT;
        }
        IWDG_FEED();
    }

    /* 鎵撳紑 QE (Status Register 2 bit1), 浣胯兘 4 绾胯/鍐欍€?     * 閮ㄥ垎鎵规鐨?W25Q64 鍑哄巶鏈疆浣?QE, 蹇呴』鏄惧紡鎵撳紑, 鍚﹀垯 4 绾夸紶杈撹鍥炲叏 0銆?*/
    W25_EnableQuadMode();

    if (s_qspi_fault) {
        return W25_ERR_TIMEOUT;
    }
    g_w25_init_ok = 1u;
    return W25_OK;
}

/*===========================================================================
 * 鍐欎娇鑳?/ 绛夊緟绌洪棽 / 瑙ｉ櫎淇濇姢 / JEDEC ID / 鎵撳紑 QE
 *===========================================================================*/
static void W25_WriteEnable(void)  { QSPI_WriteCmd(W25_CMD_WRITE_ENABLE); }

static W25_Status_t W25_WaitBusy(void)
{
    W25_Status_t st = W25_WaitForBsy();
    uint32_t     t0;

    if (st != W25_OK) return st;

    /* 鑷姩杞缁撴潫鍚庡啀閫愭璇?SR1 鍏滃簳 (閮ㄥ垎鍣ㄤ欢/鏃跺簭涓?SM 鍙兘鎻愬墠杩斿洖);
     * 鍚屾牱鎸?W25_BUSY_OP_MS 灏侀《骞跺杺鐙?(R3-F)銆?*/
    t0 = SYS_GetSysTickCnt();
    while ((W25_ReadSR1() & W25_SR1_BUSY) != 0) {
        if (W25_Timeout(t0, W25_BUSY_OP_MS)) {
            s_qspi_fault = 1u;
            return W25_ERR_TIMEOUT;
        }
        IWDG_FEED();
    }
    return W25_OK;
}

/*---------------------------------------------------------------------------
 * 瑙ｉ櫎鍧椾繚鎶? *
 * 鍙竻 SR1 鐨勪繚鎶や綅 (BP2..BP0 / TB / SEC); SR2 鍐欏洖 **QE=1** 鈥斺€?璋冪敤鏈嚱鏁扮殑
 * 鍞竴璺緞鏄?W25_DetectSize(), 鑰屽畠鍓嶉潰 W25_Init() 宸茬粡鎵撳紑 QE, 杩欓噷鎶?QE 涓€璧? * 鍐欏洖鍙伩鍏?闄嶇骇鍒?1 绾胯"杩欑闈欓粯澶辫触銆? *
 * 鈿?鏈嚱鏁颁笉棰濆璇?SR2 鍒?CMP/SRP1: 鐪佷竴鏉?SPI 浜嬪姟, 涓?CMP/SRP1 鍙細鍦ㄥ閮? *   鐑у綍鍣ㄧ粰鍣ㄤ欢涓婇攣鏃跺嚭鐜?(閭ｇ鎯呭喌涓?SR1 鐨勪繚鎶や綅蹇呯劧涔熼潪 0, 鍚屾牱浼氳蛋鍐?SR
 *   鍒嗘敮)銆侺CD 鑷椤典細鏄剧ず JEDEC ID, 鐪熼亣鍒颁笂閿佸櫒浠舵椂浠?鍐欏叆澶辫触"鑳界湅鍑烘潵銆? *---------------------------------------------------------------------------*/
static W25_Status_t W25_Unlock_Legacy(void)
{
    uint8_t sr1 = W25_ReadSR1();

    if ((sr1 & W25_SR1_PROTECT_MASK) == 0) {
        return W25_OK;
    }

    return W25_WriteSR((uint8_t)(sr1 & ~W25_SR1_PROTECT_MASK), W25_SR2_QE);
}

uint32_t W25_ReadJEDEC_ID_Legacy(void)
{
    QSPI_ComConfig_InitTypeDef cfg;
    uint32_t res = 0;
    uint32_t i;
    uint32_t t0;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_READ_JEDEC_ID;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetLen(3);
    QSPI_Start(QSPI1);

    t0 = SYS_GetSysTickCnt();
    for (i = 0; i < 3; ) {
        if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
            res = (res << 8) | QSPI_ReceiveData8(QSPI1);
            i++;
        } else if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            /* R3-F: 璇?ID 涔熶笉鑳芥绛?鈥斺€?杩斿洖 0 (= CHECK QSPI IO) */
            s_qspi_fault = 1u;
            QSPI_ClearFT_TC();
            return 0u;
        }
    }
    QSPI_ClearFT_TC();
    return res;
}

/*---------------------------------------------------------------------------
 * 鎵撳紑 QE (Status Register 2 bit1), 浣胯兘 4 绾胯/鍐? *
 * 閮ㄥ垎鎵规鐨?W25Q64/W25Q256 鍑哄巶鏈疆浣?QE, 涓嶆墦寮€鏃?4 绾夸紶杈撲細璇诲洖鍏?0銆? * 宸茬疆浣嶅垯鐩存帴杩斿洖, 涓嶉噸澶嶅啓鐘舵€佸瘎瀛樺櫒 (鍐?SR 鏈夊鍛? 涓斿繀椤诲厛鎶?SR2 璇诲洖鏉?銆? * 鏈嚱鏁颁篃鏄?W25_ReadSR2() 鐨勫敮涓€璋冪敤鐐广€? *---------------------------------------------------------------------------*/
void W25_EnableQuadMode_Legacy(void)
{
    uint8_t sr1 = W25_ReadSR1();
    uint8_t sr2 = W25_ReadSR2();

    if (sr2 & W25_SR2_QE) {
        return;
    }
    sr2 |= W25_SR2_QE;
    W25_WriteSR(sr1, sr2);
}

/*---------------------------------------------------------------------------
 * 32MB 鍣ㄤ欢杩涘叆 4 瀛楄妭鍦板潃妯″紡
 *
 * W25Q256JV 鎵嬪唽 搂6.1.4 / 搂8.2.8-8.2.9:
 *   路 涓婄數鍦板潃妯″紡鐢遍潪鏄撳け浣?ADP(Status Register-3, 鍑哄巶 0) 鍐冲畾 鈫?榛樿 3 瀛楄妭;
 *   路 3 瀛楄妭妯″紡涓?>16MB 鐨勫尯鍩熻闈犳墿灞曞湴鍧€瀵勫瓨鍣?A24)閫夋嫨, 3 瀛楄妭鎸囦护鐨勫湴鍧€
 *     浼氳鎴柇鍦ㄤ綆 128Mb 鈥斺€?鑻ュ繕璁?B7h, 鍐?0x1000000 瀹為檯浼氳惤鍒?0x0000000;
 *   路 鍙?"Enter 4-Byte Address Mode (B7h)" 鍚?*鎵€鏈夊甫鍦板潃鐨勬寚浠ら兘瑕?4 瀛楄妭鍦板潃**,
 *     褰撳墠妯″紡鐢?Status Register-3 鐨?ADS 浣嶆寚绀? 杞?纭浣嶄細娓呮帀璇ユā寮忋€? *
 * 鍥犳鏈嚱鏁? 鍙?B7h 鈫?璇?SR3 鏍￠獙 ADS=1 鈫?鎵嶆妸 QSPI 鐨?ADSize 鍒囨垚 32 浣嶃€? * 鏍￠獙澶辫触鍒欓€€鍖栧洖 8MB 鍑犱綍 (瀹佸彲灏戠敤瀹归噺, 涔熺粷涓嶆寜 31MB 鍘诲啓涓€涓細琚埅鏂殑鍦板潃)銆? *---------------------------------------------------------------------------*/
static void W25_Enter4ByteMode(void)
{
    QSPI_WriteCmd(W25_CMD_EN4B);
    Delay_Us(50);

    if (W25_ReadSR3() & W25_SR3_ADS) {
        g_flash_addr_bytes = 4;
    } else {
        g_errors.flash_write_errors++;
        g_flash_addr_bytes = 3;
        g_flash_cap_code   = SN_FLASH_FLAG_8MB;
        g_flash_total_size = FLASH_TOTAL_SIZE_8MB;
        g_flash_user_end   = FLASH_USER_END_8MB;
        W25_SetFSize(W25_QSPI_FSIZE_8MB);
    }
}

/*===========================================================================
 * 瀹归噺妫€娴? *===========================================================================*/
void W25_DetectSize_Legacy(void)
{
    uint32_t id = W25_ReadJEDEC_ID();

    switch (id) {
        case W25_JEDEC_ID_8MB:
            g_flash_addr_bytes = 3;
            g_flash_cap_code   = SN_FLASH_FLAG_8MB;
            g_flash_total_size = FLASH_TOTAL_SIZE_8MB;
            g_flash_user_end   = FLASH_USER_END_8MB;
            W25_SetFSize(W25_QSPI_FSIZE_8MB);
            break;

        case W25_JEDEC_ID_32MB:
            g_flash_cap_code   = SN_FLASH_FLAG_32MB;
            g_flash_total_size = FLASH_TOTAL_SIZE_32MB;
            g_flash_user_end   = FLASH_USER_END_32MB;
            W25_SetFSize(W25_QSPI_FSIZE_32MB);
            W25_Enter4ByteMode();      /* 澶辫触浼氳嚜鍔ㄩ€€鍥?8MB 鍑犱綍 */
            break;

        default:
            /* 鏃犳硶璇嗗埆鏃舵寜 8MB 澶勭悊 (LCD 鑷椤典細鏄剧ず UNKNOWN ID) */
            g_flash_addr_bytes = 3;
            g_flash_cap_code   = SN_FLASH_FLAG_8MB;
            g_flash_total_size = FLASH_TOTAL_SIZE_8MB;
            g_flash_user_end   = FLASH_USER_END_8MB;
            W25_SetFSize(W25_QSPI_FSIZE_8MB);
            break;
    }

    g_flash_user_size = g_flash_user_end - FLASH_USER_START + 1;

    W25_Unlock();
}

bool W25_AddrValid(uint32_t addr, uint32_t len)
{
    if (addr >= g_flash_total_size) return false;
    if ((addr + len) > g_flash_total_size) return false;
    if ((addr + len) < addr) return false;      /* 婧㈠嚭 */
    return true;
}

/*===========================================================================
 * 璇? *===========================================================================*/
void W25_Read_Legacy(uint32_t addr, uint8_t *buf, uint32_t len)
{
    QSPI_ComConfig_InitTypeDef cfg;

    if (!W25_AddrValid(addr, len) || len == 0) return;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_1Line;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_READ_DATA;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetAddress(QSPI1, addr);
    QSPI_SetLen(len);
    QSPI_Start(QSPI1);
    QSPI_Receive(buf, len);
    QSPI_ClearFT_TC();
}

void W25_ReadFast_Legacy(uint32_t addr, uint8_t *buf, uint32_t len)
{
    QSPI_ComConfig_InitTypeDef cfg;

    if (!W25_AddrValid(addr, len) || len == 0) return;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_1Line;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_FAST_READ;
    cfg.QSPI_ComConfig_DummyCycles = 8;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetAddress(QSPI1, addr);
    QSPI_SetLen(len);
    QSPI_Start(QSPI1);
    QSPI_Receive(buf, len);
    QSPI_ClearFT_TC();
}

/*===========================================================================
 * 4 绾?DMA 璇?鈥斺€?鐢?QSPI 澶栬鑷甫鐨?DMA 寮曟搸, CPU 涓嶅弬涓庢暟鎹惉杩? *
 * 纭欢渚濇嵁 (鏁版嵁鎵嬪唽 24 绔?QSPI):
 *   路 R32_QSPI_DMA (0x4000E434) [17:0] RB_QSPI_DMA_ADDR = "QSPI 鏁版嵁缂撳啿鍖哄湴鍧€"
 *     鈫?18 浣? 瑕嗙洊 256KB RAM, 鍥犳缂撳啿鍖哄繀椤昏惤鍦?RAM 鍐呫€? 瀛楄妭瀵归綈;
 *   路 R32_QSPI_CR 鐨?RB_QSPI_DMAEN(bit2) = "1: 浣胯兘 DMA", 缃?1 鍚庨棿鎺ヨ妯″紡涓? *     鏀跺埌鐨勬暟鎹敱纭欢鐩存帴鍐欏叆涓婇潰鐨勭紦鍐插尯, 涓嶅啀闇€瑕?CPU 閫愬瓧鑺傝 FIFO;
 *   路 R32_QSPI_SR 鐨?RB_QSPI_TCF(浼犺緭瀹屾垚) / RB_QSPI_BUSY(鎬荤嚎蹇? 鐢ㄤ簬鏀跺熬,
 *     RB_QSPI_IDLEF = "缃?1 鏃?QSPI 鎬荤嚎澶勪簬绌洪棽鐘舵€?(鐢靛钩鏍囧織)銆? * 瀹樻柟 EXAM/QSPI/QSPI_FLASH_DMA 鐨?QSPI_DMAGetData_QuadIO() 鐢ㄦ硶涓€鑷淬€? *
 * 涓轰粈涔堣鎷嗘垚 Start/Wait 涓ゆ: 鍔ㄧ敾鎾斁鏃?涓嬩竴鎵?QSPI 璇?涓?鏈壒 SPI 鎺ㄥ睆"
 *   蹇呴』鐪熸骞惰 (瑙?animation.c 鐨?PushRows); 鑻ヨ鏄樆濉炵殑, 涓ょ骇浼犲姩鍙兘涓茶,
 *   甯х巼浼氳 QSPI 璇绘椂闂存嫋浣忋€? *
 * 鈿?鐢ㄦ硶绾︽潫: Start 涔嬪悗蹇呴』閰嶅璋冪敤 Wait; 鏈熼棿 CPU 涓嶅緱璁块棶璇ョ紦鍐插尯;
 *   闀垮害涓嶅緱涓?0; 缂撳啿鍖?4 瀛楄妭瀵归綈 (涓嶆弧瓒虫椂鑷姩閫€鍥?CPU FIFO 鎼繍)銆? *===========================================================================*/
static void W25_QuadReadCfg(uint32_t addr, uint32_t len)
{
    QSPI_ComConfig_InitTypeDef cfg;

    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_1Line;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_4Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_FAST_READ_Q;  /* 0x6B: 1绾挎寚浠?鍦板潃, 4绾挎暟鎹? 8 dummy */
    cfg.QSPI_ComConfig_DummyCycles = 8;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetAddress(QSPI1, addr);
    QSPI_SetLen(len);
}

void W25_ReadDMA_Start_Legacy(uint32_t addr, uint8_t *buf, uint32_t len)
{
    if (len == 0 || !W25_AddrValid(addr, len)) {
        return;
    }

    QSPI_WaitIdle();

    if ((((uint32_t)buf & 3u) != 0u) || len > 0x3FFFFu) {
        /* 缂撳啿鍖轰笉婊¤冻 DMA 绾︽潫: 閫€鍥?CPU 鎼繍 (浠嶇劧闃诲, 浣嗕繚璇佹纭? */
        W25_QuadReadCfg(addr, len);
        QSPI_EnableQuad(QSPI1, ENABLE);
        QSPI_Start(QSPI1);
        QSPI_Receive(buf, len);
        QSPI_ClearFT_TC();
        QSPI_EnableQuad(QSPI1, DISABLE);
        return;
    }

    W25_QuadReadCfg(addr, len);
    QSPI_EnableQuad(QSPI1, ENABLE);          /* RB_QSPI_SIOXEN: IO0~IO3 璧版暟鎹?*/
    QSPI_DMACmd(QSPI1, ENABLE);              /* RB_QSPI_DMAEN */
    QSPI_SetDMAAddress(QSPI1, (uint32_t)buf);
    QSPI_ClearFT_TC();                       /* 娓呮帀涓婁竴娆℃畫鐣欑殑 FT/TC, 鍚﹀垯 Wait 浼氱珛鍒昏繑鍥?*/
    QSPI_Start(QSPI1);                       /* 鍚姩鍚庣珛鍗宠繑鍥? 鐢?Wait 鏀跺熬 */
}

void W25_ReadDMA_Wait_Legacy(void)
{
    uint32_t t0;

    if ((QSPI1->CR & QSPI_CR_DMAEN) == 0u) {
        return;                              /* 鏈涓嶆槸 DMA 浼犺緭 (鎴栧凡鏀跺熬) */
    }

    /* R3-F: TC 绛夊緟鍔犺秴鏃?鈥斺€?鍔ㄧ敾鎾斁璺緞涔熻蛋杩欓噷, 涓嶈兘璁?QSPI 寮傚父鎷栨涓诲惊鐜€?*/
    t0 = SYS_GetSysTickCnt();
    while (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_TC) == RESET) {
        if (W25_Timeout(t0, W25_QSPI_TIMEOUT_MS)) {
            s_qspi_fault = 1u;
            break;
        }
    }
    QSPI_ClearFlag(QSPI1, QSPI_FLAG_TC);
    QSPI_WaitIdle();                         /* 绛?BUSY 娓呴浂 */
    QSPI_DMACmd(QSPI1, DISABLE);
    QSPI_EnableQuad(QSPI1, DISABLE);
    QSPI_ClearFT_TC();
}

/* 闃诲鐗?4 绾胯 (璇箟 = Start + Wait), 渚涢渶瑕?璇诲畬鎵嶈兘寰€涓嬭蛋"鐨勮皟鐢ㄧ偣浣跨敤 */
void W25_ReadQuad_Legacy(uint32_t addr, uint8_t *buf, uint32_t len)
{
    W25_ReadDMA_Start(addr, buf, len);
    W25_ReadDMA_Wait();
}

/*===========================================================================
 * 鍐? *
 * 鏈伐绋嬪彧鐢?1 绾块〉缂栫▼ (0x02): 鍐欏叆鐨勬暟鎹噺涓嶅ぇ (BLE 姣忓潡 鈮?40B), 4 绾块〉缂栫▼
 * 鐪佷笅鐨勬椂闂村彲浠ュ拷鐣? 鍗磋澶氫竴鏉?QSPI_ENABLE_QUAD 鐨勬椂搴忓垎鏀?鈥斺€?涓嶄繚鐣欍€? *===========================================================================*/
static W25_Status_t QSPI_WritePage(uint32_t addr, const uint8_t *buf, uint16_t len)
{
    QSPI_ComConfig_InitTypeDef cfg;

    QSPI_WaitIdle();
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_1Line;
    cfg.QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_1Line;
    cfg.QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Write;
    cfg.QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize      = W25_ADSize();
    cfg.QSPI_ComConfig_Ins         = W25_CMD_PAGE_PROGRAM;
    cfg.QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetAddress(QSPI1, addr);
    QSPI_SetLen(len);
    QSPI_Start(QSPI1);
    QSPI_Send(buf, len);
    QSPI_ClearFT_TC();
    return W25_OK;
}

/* 椤电紪绋?(W25_PageProgram): 闀垮害蹇呴』 鈮?56B, 鐢辫皟鐢ㄦ柟淇濊瘉涓嶈法椤?*/
static W25_Status_t W25_PageProgram_Legacy(uint32_t addr, const uint8_t *buf, uint16_t len)
{
    if (!W25_AddrValid(addr, len) || len == 0) return W25_ERR_ADDR_OOB;
    if (len > FLASH_PAGE_SIZE) len = FLASH_PAGE_SIZE;

    W25_WriteEnable();
    QSPI_WritePage(addr, buf, len);
    return W25_WaitBusy();
}

/* 閫愰〉鍐欏叆 (涓嶅仛鎿﹂櫎, 涓嶈法椤? */
static W25_Status_t W25_WriteNoErase_Legacy(uint32_t addr, const uint8_t *buf, uint32_t len)
{
    uint32_t written = 0;

    while (written < len) {
        uint32_t cur   = addr + written;
        uint16_t space = (uint16_t)(FLASH_PAGE_SIZE - (cur & (FLASH_PAGE_SIZE - 1)));
        uint16_t chunk = (uint16_t)((len - written) < space ? (len - written) : space);
        W25_Status_t st;

        st = W25_PageProgram(cur, buf + written, chunk);
        if (st != W25_OK) return st;
        written += chunk;
    }
    return W25_OK;
}

/* 鍥炶鏍￠獙 (64B 涓€灏忔, 閬垮厤鍗犲ぇ鍧楁爤) */
static W25_Status_t W25_Verify_Legacy(uint32_t addr, const uint8_t *buf, uint32_t len)
{
    uint8_t tmp[64];
    uint32_t off = 0;

    while (off < len) {
        uint32_t chunk = (len - off) > sizeof(tmp) ? sizeof(tmp) : (len - off);
        uint32_t i;

        W25_Read(addr + off, tmp, chunk);
        for (i = 0; i < chunk; i++) {
            if (tmp[i] != buf[off + i]) {
                return W25_ERR_VERIFY_FAIL;
            }
        }
        off += chunk;
    }
    return W25_OK;
}

/*---------------------------------------------------------------------------
 * 鍐欏叆: 浠庢墖鍖洪寮€濮嬪氨鎿︽暣涓墖鍖? 璺ㄦ墖鍖烘椂閫愭墖鍖哄鐞嗐€? *
 * 鈿?杩欐槸**璇?鏀?鍐欎箣澶栫殑鏈€绠€绛栫暐**: 鍙湁钀藉湪 4KB 鎵囧尯棣栫殑鍦板潃鎵嶄細鍏堟摝闄?
 *   鍥犳瀹夸富蹇呴』鍏堝彂 CMD=0x20 鎿﹂櫎鏁翠釜鐢ㄦ埛鍖哄啀椤哄簭浼犺緭 (APP 鐨勬祦绋嬪姝?銆? *   鑻ュ鐫€宸插啓杩囩殑鎵囧尯涓棿杩藉姞鏁版嵁, 鍐欏叆浼氫笌鏃ф暟鎹寜浣嶇浉涓?(Flash 鐗规€?,
 *   缁撴灉涓嶆槸鏂版暟鎹€? *---------------------------------------------------------------------------*/
W25_Status_t W25_Write_Legacy(uint32_t addr, const uint8_t *buf, uint32_t len)
{
    uint32_t written = 0;

    if (!W25_AddrValid(addr, len)) return W25_ERR_ADDR_OOB;
    if (len == 0) return W25_OK;

    while (written < len) {
        uint32_t cur = addr + written;

        /* 鍛戒腑鎵囧尯棣?鈫?鎿﹂櫎鏁翠釜鎵囧尯 */
        if ((cur & (FLASH_SECTOR_SIZE - 1)) == 0) {
            W25_Status_t st = W25_SectorErase(cur);
            if (st != W25_OK) return st;
        }

        {
            uint32_t left_in_sector = FLASH_SECTOR_SIZE - (cur & (FLASH_SECTOR_SIZE - 1));
            uint32_t chunk = (len - written) < left_in_sector ? (len - written) : left_in_sector;
            W25_Status_t st = W25_WriteNoErase(cur, buf + written, chunk);
            if (st != W25_OK) return st;
            written += chunk;
        }
    }
    return W25_OK;
}

/* 鍐欏叆 + 鍥炶鏍￠獙, 澶辫触閲嶈瘯 retry 娆°€? * 杩斿洖鍊煎尯鍒?W25_ERR_VERIFY_FAIL (鍐欏叆鎴愬姛浣嗗洖璇讳笉涓€鑷? 涓庡叾瀹冮敊璇?
 * 鐢辫皟鐢ㄦ柟鍒嗗埆绱姞 flash_verify_errors / flash_write_errors (鏈嚱鏁颁笉鑷璁℃暟,
 * 閬垮厤涓庤皟鐢ㄦ柟閲嶅缁熻)銆?*/
W25_Status_t W25_WriteWithRetry_Legacy(uint32_t addr, const uint8_t *buf, uint32_t len, uint8_t retry)
{
    W25_Status_t st = W25_ERR_VERIFY_FAIL;
    uint8_t n;

    for (n = 0; n < retry; n++) {
        st = W25_Write(addr, buf, len);
        if (st == W25_OK) {
            st = W25_Verify(addr, buf, len);
            if (st == W25_OK) return W25_OK;
        }
        Delay_Ms(10);
    }
    return st;
}

/*===========================================================================
 * 鎿﹂櫎
 *===========================================================================*/
W25_Status_t W25_SectorErase_Legacy(uint32_t addr)
{
    if (!W25_AddrValid(addr, 1)) return W25_ERR_ADDR_OOB;

    W25_WriteEnable();
    QSPI_CmdWithAddress(W25_CMD_SECTOR_ERASE, addr);
    return W25_WaitBusy();
}

W25_Status_t W25_BlockErase64K_Legacy(uint32_t addr)
{
    if (!W25_AddrValid(addr, 1)) return W25_ERR_ADDR_OOB;

    W25_WriteEnable();
    QSPI_CmdWithAddress(W25_CMD_BLOCK_ERASE_64K, addr);
    return W25_WaitBusy();
}

/* 鍖哄煙鎿﹂櫎: 瀵归綈鍒?4KB, 鏁?64KB 鍧楄蛋鍧楁摝闄ゅ姞閫? 鍏朵綑閫愭墖鍖恒€? * 闀胯€楁椂璺緞, 姣忎釜鎿﹂櫎鍗曞厓鍚庡杺鐙椼€?*/
W25_Status_t W25_EraseArea_Legacy(uint32_t start_addr, uint32_t end_addr)
{
    uint32_t a;

    if (end_addr < start_addr) return W25_ERR_ADDR_OOB;
    if (!W25_AddrValid(start_addr, 1)) return W25_ERR_ADDR_OOB;
    if (end_addr >= g_flash_total_size) end_addr = g_flash_total_size - 1;

    a = start_addr & ~(uint32_t)(FLASH_SECTOR_SIZE - 1);   /* 鍚戜笅瀵归綈 */

    while (a <= end_addr) {
        W25_Status_t st;

        /* 鏁?64KB 鍧椾笖瀵归綈 鈫?鐢ㄥ潡鎿﹂櫎鍔犻€?*/
        if (((a & 0xFFFF) == 0) && ((a + W25_BLOCK64K_SIZE - 1) <= end_addr)) {
            st = W25_BlockErase64K(a);
            a += W25_BLOCK64K_SIZE;
        } else {
            st = W25_SectorErase(a);
            a += FLASH_SECTOR_SIZE;
        }
        if (st != W25_OK) return st;
        IWDG_FEED();
    }
    return W25_OK;
}

W25_Status_t W25_EraseAreaWithRetry_Legacy(uint32_t start_addr, uint32_t end_addr, uint8_t retry)
{
    W25_Status_t st = W25_ERR_TIMEOUT;
    uint8_t n;

    for (n = 0; n < retry; n++) {
        st = W25_EraseArea(start_addr, end_addr);
        if (st == W25_OK) return W25_OK;
        Delay_Ms(10);
    }
    return st;
}


/* ===========================================================================
 * [BRING-UP DFM] dual-flash-mode implementation of W25 API
 * Calibrated rules:
 *   address : QSPI_AR = 2 * W25_addr   (both flashes use AR>>1)
 *   read    : read 2N bytes from AR=2A, take ODD positions => FLASH2 (W25)
 *   write   : send 2N-byte stream: even=dummy(0x00), odd=real data
 *   erase   : cmd 0x20/0xD8 + AR=2A
 *   no-address cmds: read even count, take odd positions
 *   DR must be accessed 8-bit; write DIR is data-lines-as-input-pullup
 * =========================================================================== */
#define DFM_CMD_WE          0x06u
#define DFM_CMD_WRSR        0x01u
#define DFM_CMD_RDSR1       0x05u
#define DFM_CMD_READ        0x03u
#define DFM_CMD_READ_Q      0x6Bu      /* [V4.30.0] DFM 鍥涚嚎璇?(Fast Read Quad Output) */
#define DFM_CMD_PROGRAM     0x02u
#define DFM_CMD_SE          0x20u
#define DFM_CMD_BE64        0xD8u
#define DFM_CMD_JEDEC       0x9Fu
#define DFM_CMD_RESET_EN    0x66u
#define DFM_CMD_RESET       0x99u

#define DFM_CHUNK           256u
#define DFM_WR_MAX          8u        /* write FIFO accepts <= 16-byte stream */

#if DFM_QUAD_READ
static void dfm_ccr_quad_read(uint32_t qaddr, uint32_t raw_len);
#endif

volatile uint32_t g_wsp[8];
volatile uint32_t g_wv[4];
volatile uint32_t g_wt[8];
volatile uint32_t g_wsc[8];
volatile uint8_t  g_wsc_rd[64];
volatile uint8_t  g_wsc_id[4];

static uint8_t s_dfm_io[DFM_CHUNK * 2u];

/* [PERF] DFM read DMA landing buffer (raw 2N bytes, 4-byte aligned; odd bytes are data).
 * QSPI has built-in DMA: R32_QSPI_DMA holds RAM address, CR.DMAEN enables it. */
#define DFM_DMA_CHUNK   4096u
volatile uint32_t g_dma_ok_cnt = 0u;
volatile uint32_t g_dma_err_to = 0u;
volatile uint32_t g_dma_err_te = 0u;
volatile uint32_t g_dma_tail_wait = 0u;
static uint8_t s_dfm_dma[DFM_DMA_CHUNK * 2u] __attribute__((aligned(4)));

__HIGH_CODE
static void dfm_delay_us(uint32_t n)
{
    uint32_t t0, tnow, ticks;

    if (n == 0u) { return; }
    t0 = SYS_GetSysTickCnt();
    if (t0 == 0u) {
        volatile uint32_t i;
        while (n--) { for (i = 0; i < 8u; i++) { __nop(); } }
        return;
    }
    ticks = (n * SYS_TICKS(1)) / 1000u;
    if (ticks == 0u) { ticks = 1u; }
    do { tnow = SYS_GetSysTickCnt(); } while ((uint32_t)(tnow - t0) < ticks);
}

__HIGH_CODE
static void dfm_recover(void)
{
    QSPI1->CR |= QSPI_CR_ABORT;
    dfm_delay_us(5);
    QSPI1->CR &= ~QSPI_CR_ABORT;
    QSPI1->SR = 0x1Fu;
}

__HIGH_CODE
static int dfm_wait_tc(uint32_t ms)
{
    uint32_t i;
    for (i = 0; i < ms * 100u; i++) {
        uint32_t sr = QSPI1->SR;
        if (sr & QSPI_SR_TEF) { dfm_recover(); return -1; }
        if (sr & QSPI_SR_TCF) { QSPI1->SR = 0x1Fu; return 1; }
        if ((i & 0x3Fu) == 0u) { WDT_FEED(); }
        dfm_delay_us(10);
    }
    return 0;
}

static void dfm_gpio(void)
{
    GPIOB_ModeCfg(GPIO_Pin_19, GPIO_ModeOut_PP_5mA);
    GPIOB_ModeCfg(GPIO_Pin_18, GPIO_ModeOut_PP_5mA);
    GPIOB_SetBits(GPIO_Pin_18);
    GPIOB_ModeCfg(GPIO_Pin_0,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_1,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_21, GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_20, GPIO_ModeIN_PU);
}

static void dfm_qspi_init(void)
{
    QSPI_InitTypeDef init;

    QSPI_Cmd(QSPI1, DISABLE);
    dfm_delay_us(200);
    init.QSPI_Prescaler = 1;
    init.QSPI_CKMode    = QSPI_CKMode_Mode0;
    init.QSPI_CSHTime   = QSPI_CSHTime_8Cycle;
    init.QSPI_FSize     = 23;
    init.QSPI_FSelect   = QSPI_FSelect_1;
    init.QSPI_DFlash    = QSPI_DFlash_Enable;
    QSPI_Init(QSPI1, &init);
    QSPI_SetFIFOThreshold(QSPI1, 1);
    QSPI_EnableQuad(QSPI1, DISABLE);
    QSPI_Cmd(QSPI1, ENABLE);
    dfm_delay_us(200);
    QSPI1->SR = 0x1Fu;
}

__HIGH_CODE
static int dfm_xfer(uint8_t ins, uint32_t qaddr, int has_addr,
                    const uint8_t *wr, uint8_t *rd, uint32_t len)
{
    uint32_t ccr, k, guard;

    QSPI1->CR &= ~QSPI_CR_START;
    QSPI1->SR = 0x1Fu;
    for (guard = 0; guard < 400u && (QSPI1->SR & QSPI_SR_BUSY); guard++) {
        WDT_FEED();
        dfm_delay_us(10);
    }
    QSPI1->SR = 0x1Fu;

    ccr = (uint32_t)ins | QSPI_CCR_IMODE_0;
    if (has_addr) { ccr |= QSPI_CCR_ADMODE_0 | QSPI_CCR_ADSIZE_1; }
    if (rd) { ccr |= QSPI_CCR_DMODE_0 | QSPI_CCR_FMODE_0; }
    else if (wr) { ccr |= QSPI_CCR_DMODE_0; }
    QSPI1->CCR = ccr;
    QSPI1->DLR = (rd || wr) ? (len - 1u) : 1u;
    if (has_addr) { QSPI1->AR = qaddr; }

    if (wr) {
        k = 0; guard = 0;
        while (k < len) {
            if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
                QSPI_SendData8(QSPI1, wr[k++]);
                guard = 0;
            } else if (++guard > 4000u) {
                dfm_recover(); return -3;
            } else {
                WDT_FEED();
                dfm_delay_us(2);
            }
        }
    }

    QSPI1->CR |= QSPI_CR_START;

    if (rd) {
        k = 0; guard = 0;
        /* 32-bit DR reads: 4 stream bytes per access (verified byte-identical).
         * Cut QSPI DR access overhead from ~3us/byte to ~0.8us/byte. */
        while (k + 4u <= len) {
            if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
                *((uint32_t *)(rd + k)) = *((volatile uint32_t *)((uint32_t)QSPI1 + 0x20u));
                k += 4u;
                guard = 0;
            } else if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_TE)) {
                dfm_recover(); return -2;
            } else if (++guard > 8000u) {
                dfm_recover(); return -3;
            } else {
                WDT_FEED();
                dfm_delay_us(1);
            }
        }
        while (k < len) {
            if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
                rd[k++] = QSPI_ReceiveData8(QSPI1);
                guard = 0;
            } else if (++guard > 4000u) {
                dfm_recover(); return -3;
            } else {
                WDT_FEED();
                dfm_delay_us(1);
            }
        }
    }
    return dfm_wait_tc(200);
}

/* [PERF] DFM read + QSPI DMA: hardware moves raw 2N bytes into s_dfm_dma; CPU only extracts odd bytes.
 * returns 1 = OK, 0 = failed (already recovered). n = useful bytes (<= DFM_DMA_CHUNK). */
/* [PERF] async DFM prefetch: QSPI hardware DMA writes raw 2N bytes to
 * s_pf_raw while the CPU decodes previously fetched data. */
#define DFM_PF_MAX  2048u
static uint8_t s_pf_raw[DFM_PF_MAX * 2u] __attribute__((aligned(4)));
static volatile uint8_t s_pf_active = 0u;
static uint16_t s_pf_len = 0u;

__HIGH_CODE
int W25_DFM_PrefetchStart(uint32_t addr, uint32_t n)
{
#if DFM_QUAD_READ
    uint32_t i;
#else
    uint32_t ccr, i;
#endif

    if (n == 0u || n > DFM_PF_MAX) { return 0; }

    QSPI1->CR &= ~QSPI_CR_START;
    QSPI1->SR = 0x1Fu;
    for (i = 0u; i < 400u && (QSPI1->SR & QSPI_SR_BUSY); i++) {
        WDT_FEED();
        dfm_delay_us(10);
    }
    QSPI1->SR = 0x1Fu;

#if DFM_QUAD_READ
    dfm_ccr_quad_read(addr, n * 2u);         /* 0x6B + 4 绾挎暟鎹?+ 8 dummy */
    QSPI_EnableQuad(QSPI1, ENABLE);          /* SIOXEN=1 (Wait 鏀跺熬鏃跺叧闂? */
#else
    ccr = (uint32_t)DFM_CMD_READ | QSPI_CCR_IMODE_0 | QSPI_CCR_ADMODE_0 |
          QSPI_CCR_ADSIZE_1 | QSPI_CCR_DMODE_0 | QSPI_CCR_FMODE_0;
    QSPI1->CCR = ccr;
    QSPI1->DLR = n * 2u - 1u;
    QSPI1->AR  = addr;
#endif

    QSPI_DMACmd(QSPI1, ENABLE);
    QSPI_SetDMAAddress(QSPI1, (uint32_t)s_pf_raw);
    QSPI_ClearFT_TC();
    QSPI1->CR |= QSPI_CR_START;

    s_pf_len = (uint16_t)n;
    s_pf_active = 1u;
    return 1;
}

__HIGH_CODE
int W25_DFM_PrefetchWait(uint8_t *out, uint32_t skip, uint32_t want)
{
    uint32_t i, t0, sr;
    int ok = 0;

    if (s_pf_active == 0u) { return 0; }
    if (want > s_pf_len) { want = s_pf_len; }

    t0 = SYS_GetSysTickCnt();
    for (;;) {
        sr = QSPI1->SR;
        if ((sr & QSPI_SR_TEF) != 0u) { break; }
        if ((sr & QSPI_SR_TCF) != 0u) { ok = 1; break; }
        if (W25_Timeout(t0, 500u)) { break; }
        WDT_FEED();
        dfm_delay_us(1);
    }
    for (i = 0u; i < 400u && ((QSPI1->SR & QSPI_SR_BUSY) != 0u); i++) {
        WDT_FEED();
        dfm_delay_us(1);
    }
    QSPI_DMACmd(QSPI1, DISABLE);
    dfm_delay_us(2);
    QSPI1->SR = 0x1Fu;
#if DFM_QUAD_READ
    QSPI_EnableQuad(QSPI1, DISABLE);
#endif
    s_pf_active = 0u;

    if (!ok) { dfm_recover(); return -1; }
    if (skip + want > s_pf_len) { want = (skip < s_pf_len) ? (s_pf_len - skip) : 0u; }
    for (i = 0u; i < want; i++) {
        out[i] = s_pf_raw[(skip + i) * 2u + 1u];
    }
    return (int)want;
}

#if DFM_QUAD_READ
/*---------------------------------------------------------------------------
 * [V4.30.0] DFM + 鍥涚嚎璇?(0x6B) 鐨?CCR/DLR 閰嶇疆
 *
 * 鍙版灦瀹炴祴 (2026-11-13, g_qp_ref vs g_qp_raw 閫愬瓧鑺傚姣? 缁撹:
 *   路 鍥涚嚎 DFM 鐨勫師濮嬫祦甯冨眬涓庡崟姣旂壒瀹屽叏鐩稿悓: 鍋舵暟瀛楄妭 = FLASH1 (鏈澘鏈帴 鈫?0),
 *     濂囨暟瀛楄妭 = FLASH2 (W25) 鏈夋晥鏁版嵁; 鍥犳涓婂眰"鍙栧鏁颁綅"鎻愬彇閫昏緫涓嶇敤鏀?
 *   路 鏃堕挓鏁颁粠 8 clk/鍘熷瀛楄妭 闄嶅埌 1 clk/鍘熷瀛楄妭 (脳8)銆? *
 * 璋冪敤绾﹀畾: 鏈嚱鏁板彧鍐?CCR/DLR/AR; SIOXEN (QSPI_EnableQuad) 鐢辫皟鐢ㄦ柟鍦? * QSPI_Start 鍓嶆墦寮€銆佹敹灏惧悗鍏抽棴 (涓庢棫鍗?Flash 鍥涚嚎璇昏矾寰勪竴鑷?銆? *---------------------------------------------------------------------------*/
static void dfm_ccr_quad_read(uint32_t qaddr, uint32_t raw_len)
{
    uint32_t ccr = (uint32_t)DFM_CMD_READ_Q | QSPI_CCR_IMODE_0 | QSPI_CCR_ADMODE_0 |
                   QSPI_CCR_ADSIZE_1 | QSPI_CCR_DMODE | (8u << 18) | QSPI_CCR_FMODE_0;
    QSPI1->CCR = ccr;
    QSPI1->DLR = raw_len - 1u;      /* DFM 蹇呴』鍋舵暟闀垮害 鈬?DLR bit0=1 */
    QSPI1->AR  = qaddr;
}
#endif /* DFM_QUAD_READ */

__HIGH_CODE
static int dfm_read_dma(uint32_t addr, uint8_t *out, uint32_t n)
{
#if DFM_QUAD_READ
    uint32_t i, t0;
#else
    uint32_t ccr, i, t0;
#endif
    uint32_t raw = n * 2u;

    if (n == 0u || n > DFM_DMA_CHUNK) { return 0; }

    QSPI1->CR &= ~QSPI_CR_START;
    QSPI1->SR = 0x1Fu;
    for (i = 0u; i < 400u && (QSPI1->SR & QSPI_SR_BUSY); i++) {
        WDT_FEED();
        dfm_delay_us(10);
    }
    QSPI1->SR = 0x1Fu;

#if DFM_QUAD_READ
    dfm_ccr_quad_read(addr, raw);            /* 0x6B + 4 绾挎暟鎹?+ 8 dummy */
    QSPI_EnableQuad(QSPI1, ENABLE);          /* SIOXEN=1: QSIOX0~3 璧板洓绾挎暟鎹?*/
#else
    ccr = (uint32_t)DFM_CMD_READ | QSPI_CCR_IMODE_0 | QSPI_CCR_ADMODE_0 |
          QSPI_CCR_ADSIZE_1 | QSPI_CCR_DMODE_0 | QSPI_CCR_FMODE_0;
    QSPI1->CCR = ccr;
    QSPI1->DLR = raw - 1u;
    QSPI1->AR  = addr;
#endif

    QSPI_DMACmd(QSPI1, ENABLE);
    QSPI_SetDMAAddress(QSPI1, (uint32_t)s_dfm_dma);
    QSPI_ClearFT_TC();
    QSPI1->CR |= QSPI_CR_START;

    t0 = SYS_GetSysTickCnt();
    for (;;) {
        uint32_t sr = QSPI1->SR;
        if ((sr & QSPI_SR_TEF) != 0u) {
            g_dma_err_te++;
            QSPI_DMACmd(QSPI1, DISABLE);
#if DFM_QUAD_READ
            QSPI_EnableQuad(QSPI1, DISABLE);
#endif
            dfm_recover();
            return 0;
        }
        if ((sr & QSPI_SR_TCF) != 0u) {
            break;
        }
        if (W25_Timeout(t0, 500u)) {
            g_dma_err_to++;
            QSPI_DMACmd(QSPI1, DISABLE);
#if DFM_QUAD_READ
            QSPI_EnableQuad(QSPI1, DISABLE);
#endif
            dfm_recover();
            return 0;
        }
        WDT_FEED();
        dfm_delay_us(1);
    }

    /* strict tail: wait until the bus is no longer busy before touching the
     * DMA landing buffer (otherwise the last bytes may still be in flight). */
    for (i = 0u; i < 400u && ((QSPI1->SR & QSPI_SR_BUSY) != 0u); i++) {
        WDT_FEED();
        dfm_delay_us(1);
        g_dma_tail_wait++;
    }
    QSPI_DMACmd(QSPI1, DISABLE);
    dfm_delay_us(2);
    QSPI1->SR = 0x1Fu;
    g_dma_ok_cnt++;

#if DFM_QUAD_READ
    QSPI_EnableQuad(QSPI1, DISABLE);
#endif

    for (i = 0u; i < n; i++) {
        out[i] = s_dfm_dma[i * 2u + 1u];
    }
    return 1;
}

#if DFM_QUAD_PROBE
/*---------------------------------------------------------------------------
 * DFM 鍥涚嚎璇绘帰閽?(鍙版灦鏍囧畾鐢? 榛樿缂栬瘧鍏抽棴)
 *
 * 鐩殑: 鍙嶆帹 "DFM + 0x6B 鍥涚嚎璇? 鏃?QSPI 鏁版嵁瀵勫瓨鍣ㄩ噷 FLASH1/FLASH2 浣嶅厓鐨? *       鎺掑垪鏂瑰紡 鈥斺€?鏉夸笂鍙湁 FLASH2(W25) 鏈夌嚎, 鎵€浠ュ洓绾胯鐨?raw 娴侀噷
 *       蹇呯劧鏄?姣忔椂閽?8bit = 4bit FLASH1 + 4bit FLASH2" 鐨勬贩鍚? 闇€瑕佸疄娴嬬‘瀹? *       鍝竴鍗婃槸 FLASH2銆佷互鍙婂崐瀛楄妭/瀛楄妭鐨勬嫾瑁呴『搴忋€? *
 * 鍋氭硶: 鍚屼竴 DFM 鍦板潃 (FLASH_USER_START, 褰撳墠涓€瀹氭湁 .cu) 璇讳袱浠?
 *   g_qp_ref[] = 鍗曟瘮鐗?DFM 鍙傝€?(鐜版湁 W25_Read 鎻愬彇鍑虹殑鏈夋晥瀛楄妭, 宸茬煡姝ｇ‘)
 *   g_qp_raw[] = 0x6B 鍥涚嚎璇荤殑鍘熷 2N 瀛楄妭 (涓嶆彁鍙?
 * 璋冭瘯鍣?dump 杩欎袱浠藉悗绂荤嚎姣斿鍗冲彲纭畾鎷艰瑙勫垯銆? *---------------------------------------------------------------------------*/
volatile uint8_t  g_qp_ref[64];
volatile uint8_t  g_qp_raw[256] __attribute__((aligned(4)));
volatile uint32_t g_qp_st[8];

void W25_DFM_QuadProbe(uint32_t dfm_addr, uint32_t n)
{
    QSPI_ComConfig_InitTypeDef cfg;
    uint32_t i, t0, sr;

    if (n > 64u) { n = 64u; }
    g_qp_st[0] = 0u;

    /* 1) 鍗曟瘮鐗?DFM 鍙傝€冩暟鎹?(鐜版湁宸查獙璇佽矾寰? */
    for (i = 0u; i < n; i++) { g_qp_ref[i] = 0; }
    W25_Read(dfm_addr, (uint8_t *)g_qp_ref, n);
    g_qp_st[0] = 1u;

    /* 2) DFM + Quad(0x6B, SIOXEN=1) 鍘熷璇? DLR=2N-1, 鏀?2N 鍘熷瀛楄妭 */
    memset(&cfg, 0, sizeof(cfg));
    cfg.QSPI_ComConfig_IMode = QSPI_ComConfig_IMode_1Line;
    cfg.QSPI_ComConfig_ADMode = QSPI_ComConfig_ADMode_1Line;
    cfg.QSPI_ComConfig_DMode = QSPI_ComConfig_DMode_4Line;
    cfg.QSPI_ComConfig_ABMode = QSPI_ComConfig_ABMode_NoAlternateByte;
    cfg.QSPI_ComConfig_FMode = QSPI_ComConfig_FMode_Indirect_Read;
    cfg.QSPI_ComConfig_SIOOMode = QSPI_ComConfig_SIOOMode_Disable;
    cfg.QSPI_ComConfig_ABSize = QSPI_ComConfig_ABSize_8bit;
    cfg.QSPI_ComConfig_ADSize = W25_ADSize();
    cfg.QSPI_ComConfig_Ins = 0x6Bu;                 /* Fast Read Quad Output */
    cfg.QSPI_ComConfig_DummyCycles = 8u;

    QSPI_WaitIdle();
    QSPI_ComConfig_Init(QSPI1, &cfg);
    QSPI_SetAddress(QSPI1, dfm_addr);
    QSPI_SetLen(n * 2u);
    QSPI_EnableQuad(QSPI1, ENABLE);
    QSPI_DMACmd(QSPI1, ENABLE);
    QSPI_SetDMAAddress(QSPI1, (uint32_t)g_qp_raw);
    QSPI_ClearFT_TC();
    QSPI_Start(QSPI1);

    t0 = SYS_GetSysTickCnt();
    for (;;) {
        sr = QSPI1->SR;
        if ((sr & QSPI_SR_TEF) != 0u) { g_qp_st[1] = 0xE1u; break; }
        if ((sr & QSPI_SR_TCF) != 0u) { g_qp_st[1] = 1u; break; }
        if (W25_Timeout(t0, 500u)) { g_qp_st[1] = 0xE2u; break; }
        WDT_FEED();
        dfm_delay_us(5);
    }
    for (i = 0u; i < 400u && ((QSPI1->SR & QSPI_SR_BUSY) != 0u); i++) {
        WDT_FEED();
        dfm_delay_us(5);
    }
    QSPI_DMACmd(QSPI1, DISABLE);
    QSPI_EnableQuad(QSPI1, DISABLE);
    QSPI_ClearFT_TC();

    g_qp_st[2] = QSPI1->SR;
    g_qp_st[3] = QSPI1->CCR;
    g_qp_st[4] = QSPI1->DCR;
    g_qp_st[5] = QSPI1->CR;
    g_qp_st[6] = n;

    /* 3) 鎭㈠鍗曟瘮鐗?DFM 閰嶇疆 (鍚庣画鍔ㄧ敾璇诲彇缁х画璧板凡楠岃瘉璺緞) */
    dfm_qspi_init();
}
#endif /* DFM_QUAD_PROBE */

__HIGH_CODE
static int dfm_read_noaddr(uint8_t ins, uint8_t *out, uint32_t n)
{
    uint32_t i;
    int st;

    if (n > DFM_CHUNK) { n = DFM_CHUNK; }
    st = dfm_xfer(ins, 0, 0, 0, s_dfm_io, n * 2u);
    for (i = 0; i < n; i++) { out[i] = s_dfm_io[i * 2u + 1u]; }
    return st;
}

static int dfm_write_sr(uint8_t sr1, uint8_t sr2)
{
    uint8_t s[4];
    int st;

    s[0] = 0x00u; s[1] = sr1;
    s[2] = 0x00u; s[3] = sr2;
    dfm_xfer(DFM_CMD_WE, 0, 0, 0, 0, 0);
    st = dfm_xfer(DFM_CMD_WRSR, 0, 0, s, 0, 4u);
    dfm_delay_us(5000);
    return st;
}

__HIGH_CODE
static uint8_t dfm_read_sr1(void)
{
    uint8_t b[2];
    b[0] = 0xFF; b[1] = 0xFF;
    dfm_read_noaddr(DFM_CMD_RDSR1, b, 2u);
    return b[0];
}

__HIGH_CODE
static int dfm_wait_busy(uint32_t ms)
{
    uint32_t i;
    for (i = 0; i < ms; i++) {
        if ((dfm_read_sr1() & 0x01u) == 0u) { return 1; }
        WDT_FEED();
        dfm_delay_us(1000);
    }
    return 0;
}

__HIGH_CODE
static int dfm_erase_cmd(uint8_t cmd, uint32_t w25_addr)
{
    int st;

    dfm_xfer(DFM_CMD_WE, 0, 0, 0, 0, 0);
    st = dfm_xfer(cmd, w25_addr, 1, 0, 0, 0);
    if (st != 1) { return -1; }
    dfm_delay_us(2000u);                 /* WIP may not be set yet right after CS rises */
    if (dfm_wait_busy(2000u) != 1) { return -2; }
    return 0;
}

W25_Status_t W25_Init(void)
{
    g_w25_init_ok = 0u;
    s_qspi_fault = 0u;
    dfm_gpio();
    dfm_qspi_init();
    dfm_xfer(DFM_CMD_RESET_EN, 0, 0, 0, 0, 0);
    dfm_xfer(DFM_CMD_RESET, 0, 0, 0, 0, 0);
    dfm_delay_us(1000u);
    dfm_write_sr(0x00u, 0x02u);
    if (dfm_wait_busy(500u) != 1) { s_qspi_fault = 1u; return W25_ERR_TIMEOUT; }
    g_w25_init_ok = 1u;
    return W25_OK;
}

uint32_t W25_ReadJEDEC_ID(void)
{
    uint8_t b[3];
    b[0] = 0; b[1] = 0; b[2] = 0;
    if (dfm_read_noaddr(DFM_CMD_JEDEC, b, 3u) != 1) { return 0u; }
    return ((uint32_t)b[0] << 16) | ((uint32_t)b[1] << 8) | b[2];
}

void W25_DetectSize(void)
{
    (void)W25_ReadJEDEC_ID();
    g_flash_addr_bytes = 3;
    g_flash_cap_code   = SN_FLASH_FLAG_8MB;
    g_flash_total_size = FLASH_TOTAL_SIZE_8MB;
    g_flash_user_end   = FLASH_USER_END_8MB;
    g_flash_user_size  = g_flash_user_end - FLASH_USER_START + 1;
}

W25_Status_t W25_WaitForBsy(void)
{
    return (dfm_wait_busy(2000u) == 1) ? W25_OK : W25_ERR_TIMEOUT;
}

void W25_EnableQuadMode(void) { (void)dfm_write_sr(0x00u, 0x02u); }
W25_Status_t W25_Unlock(void) { (void)dfm_write_sr(0x00u, 0x02u); return W25_OK; }

__HIGH_CODE
void W25_Read(uint32_t addr, uint8_t *buf, uint32_t len)
{
    uint32_t off = 0;
    if (buf == 0 || len == 0u) { return; }

    /* DFM read pairing is aligned to even flash addresses.  At an ODD start
     * address the interleaved stream is shifted by one byte: read one aligned
     * pair from (addr-1) and take its second byte, then continue aligned. */
    if ((addr & 1u) != 0u) {
        if (dfm_xfer(DFM_CMD_READ, (addr - 1u), 1, 0, s_dfm_io, 4u) != 1) { return; }
        buf[0] = s_dfm_io[3];
        buf += 1;
        addr += 1u;
        len -= 1u;
        if (len == 0u) { return; }
    }

    while (off < len) {
        uint32_t n = len - off;
        if (n > DFM_DMA_CHUNK) { n = DFM_DMA_CHUNK; }
        if (n >= 64u) {
            /* [PERF] large reads use QSPI hardware DMA (no CPU FIFO polling) */
            if (dfm_read_dma((addr + off), &buf[off], n) != 1) { break; }
        } else {
            uint32_t i;
            if (n > DFM_CHUNK) { n = DFM_CHUNK; }
            if (dfm_xfer(DFM_CMD_READ, (addr + off), 1, 0, s_dfm_io, n * 2u) != 1) { break; }
            for (i = 0; i < n; i++) { buf[off + i] = s_dfm_io[i * 2u + 1u]; }
        }
        off += n;
    }
}

void W25_ReadFast(uint32_t addr, uint8_t *buf, uint32_t len) { W25_Read(addr, buf, len); }
void W25_ReadQuad(uint32_t addr, uint8_t *buf, uint32_t len) { W25_Read(addr, buf, len); }
void W25_ReadDMA_Start(uint32_t addr, uint8_t *buf, uint32_t len) { W25_Read(addr, buf, len); }
void W25_ReadDMA_Wait(void) { }

/* [V4.8.29] microsecond-granularity WIP polling.
 * dfm_wait_busy() advances in 1 ms steps and also samples WIP too early (right
 * after the PROGRAM command WIP is often still 0), which made the caller think
 * the write failed and retry the whole block.  This helper waits a short settle
 * time first, then polls SR1 every 50 us. */
__HIGH_CODE
static int dfm_wait_ready_us(uint32_t settle_us, uint32_t timeout_us)
{
    uint32_t t0, limit;

    dfm_delay_us(settle_us);
    t0    = SYS_GetSysTickCnt();
    limit = (timeout_us * 15u) / 1000u;
    if (limit == 0u) { limit = 1u; }

    for (;;) {
        if ((dfm_read_sr1() & 0x01u) == 0u) { return 1; }
        if ((uint32_t)(SYS_GetSysTickCnt() - t0) > limit) { return 0; }
        dfm_delay_us(50u);
        WDT_FEED();
    }
}

#if !defined(BOOT_BUILD)
/*---------------------------------------------------------------------------
 * [V4.31.0] 页编程完成等待 —— 去掉固定 200µs 的盲等
 *
 * 旧实现每写 8 个有效字节都要先干等 200µs 再轮询, 238B 的 BLE 块 30 轮
 * ⇒ 仅固定等待就 6ms。这里改为:
 *   1) 每 ~5µs 轮询一次 SR1, 等 WIP 置位 (最长 2ms; 没见到就认为已写完);
 *   2) WIP 置位后等到它清零 (最长 20ms)。
 * 典型 WIP 在命令后几十 µs 内置位, 总等待 ≈ 真实页编程时间。
 *---------------------------------------------------------------------------*/
__HIGH_CODE
static int dfm_wait_program_done(void)
{
    uint32_t t0 = SYS_GetSysTickCnt();
    uint32_t seen = 0u;

    for (;;) {
        if ((dfm_read_sr1() & 0x01u) != 0u) { seen = 1u; break; }
        if (W25_Timeout(t0, 2u)) { break; }          /* 2ms 没见到 WIP: 已写完 */
        dfm_delay_us(5u);
        WDT_FEED();
    }
    if (seen == 0u) { return 1; }

    t0 = SYS_GetSysTickCnt();
    for (;;) {
        if ((dfm_read_sr1() & 0x01u) == 0u) { return 1; }
        if (W25_Timeout(t0, 20u)) { return 0; }
        dfm_delay_us(10u);
        WDT_FEED();
    }
}
#endif /* !BOOT_BUILD */


/*---------------------------------------------------------------------------
 * [V4.32.0] 快速页编程 (DFM, 单条命令 ≤256 有效字节)
 *
 * 台架验证 (W25_WR_BENCH) 的正确发送序列:
 *   1) 配 CCR/DLR/AR (0x02, 1线, 24bit 地址);
 *   2) 先按字节写 DR 预填 16 字节 (QSPI 写流控: FIFO 空时移位器暂停;
 *      首次写 DR 会触发命令, 预填可保证启动瞬间不断流);
 *   3) 写 CR.START;
 *   4) 按 FLEVEL<32 紧循环喂剩余字节, 直到 rawlen 全部进 FIFO;
 *   5) 等 TCF; 返回后由调用方等 WIP (页编程 tPP)。
 * 实测 (512 raw = 256B 页): 发送 77µs + tPP 370µs; 32/64/.../512 raw 全部通过回读校验。
 *---------------------------------------------------------------------------*/
#if !defined(BOOT_BUILD)
__HIGH_CODE
static int dfm_program_page(uint32_t addr, const uint8_t *raw, uint32_t rawlen)
{
    uint32_t ccr, i, j, t0, sr, lvl, prefill;

    QSPI1->CR &= ~QSPI_CR_START;
    QSPI1->SR = 0x1Fu;
    t0 = SYS_GetSysTickCnt();
    while ((QSPI1->SR & QSPI_SR_BUSY) != 0u && !W25_Timeout(t0, 50u)) { WDT_FEED(); }
    QSPI1->SR = 0x1Fu;

    ccr = (uint32_t)DFM_CMD_PROGRAM | QSPI_CCR_IMODE_0 | QSPI_CCR_ADMODE_0 |
          QSPI_CCR_ADSIZE_1 | QSPI_CCR_DMODE_0;
    QSPI1->CCR = ccr;
    QSPI1->DLR = rawlen - 1u;
    QSPI1->AR  = addr;

    prefill = (rawlen < 16u) ? rawlen : 16u;
    for (j = 0u; j < prefill; j++) {
        QSPI_SendData8(QSPI1, raw[j]);
    }
    QSPI1->CR |= QSPI_CR_START;

    {
        uint32_t guard = 0u;
        while (j < rawlen) {
            sr = QSPI1->SR;
            if ((sr & QSPI_SR_TEF) != 0u) { QSPI1->SR = 0x1Fu; return 0; }
            lvl = (sr & QSPI_SR_FLEVEL) >> 8;
            if (lvl < 32u) {
                QSPI_SendData8(QSPI1, raw[j]);
                j++;
            } else if (++guard > 500000u) {
                QSPI1->SR = 0x1Fu;
                return 0;
            } else {
                WDT_FEED();
            }
        }
    }
    for (i = 0u; i < 20000u; i++) {
        sr = QSPI1->SR;
        if ((sr & QSPI_SR_TCF) != 0u) { break; }
        if ((sr & QSPI_SR_TEF) != 0u) { QSPI1->SR = 0x1Fu; return 0; }
        WDT_FEED();
    }
    QSPI1->SR = 0x1Fu;
    return (i < 20000u) ? 1 : 0;
}
#endif /* !BOOT_BUILD */

__HIGH_CODE
W25_Status_t W25_PageProgram(uint32_t addr, const uint8_t *data, uint16_t len)
{
    uint32_t off = 0;
    W25_Status_t ok = W25_OK;

    if (data == 0 || len == 0u) { return W25_OK; }
    while (off < len) {
        uint32_t n = (uint32_t)len - off;
        uint32_t i;
        uint32_t room = 256u - ((addr + off) & 0xFFu);
        if (n > room) { n = room; }
#if defined(BOOT_BUILD)
        if (n > DFM_WR_MAX) { n = DFM_WR_MAX; }
#endif
        for (i = 0; i < n; i++) {
            s_dfm_io[i * 2u + 0u] = 0x00u;
            s_dfm_io[i * 2u + 1u] = data[off + i];
        }
        dfm_xfer(DFM_CMD_WE, 0, 0, 0, 0, 0);
#if defined(BOOT_BUILD)
        g_wsp[5] = (uint32_t)dfm_xfer(DFM_CMD_PROGRAM, (addr + off), 1, s_dfm_io, 0, n * 2u);
#else
        if ((n * 2u) <= 16u) {
            g_wsp[5] = (uint32_t)dfm_xfer(DFM_CMD_PROGRAM, (addr + off), 1, s_dfm_io, 0, n * 2u);
        } else {
            g_wsp[5] = (uint32_t)dfm_program_page((addr + off), s_dfm_io, n * 2u);
        }
#endif
        if (g_wsp[5] != 1u) { ok = W25_ERR_TIMEOUT; break; }
#if defined(BOOT_BUILD)
        g_wsp[6] = (uint32_t)dfm_wait_ready_us(200u, 20000u);
#else
        /* [V4.31.0] 自适应 WIP 等待: 不再固定 200µs 盲等 */
        g_wsp[6] = (uint32_t)dfm_wait_program_done();
#endif
        if (g_wsp[6] != 1u) { ok = W25_ERR_TIMEOUT; break; }
        off += n;
    }
    return ok;
}

__HIGH_CODE
W25_Status_t W25_WriteNoErase(uint32_t addr, const uint8_t *buf, uint32_t len)
{
    W25_Status_t st = W25_PageProgram(addr, buf, (uint16_t)((len > 0xFFFFu) ? 0xFFFFu : len));
    if (st != W25_OK) { return st; }
    return (dfm_read_sr1() & 0x01u) ? W25_ERR_TIMEOUT : W25_OK;
}

__HIGH_CODE
W25_Status_t W25_Verify(uint32_t addr, const uint8_t *buf, uint32_t len)
{
    uint32_t off = 0;
    uint8_t tmp[32];
    while (off < len) {
        uint32_t n = len - off;
        uint32_t i;
        if (n > sizeof(tmp)) { n = sizeof(tmp); }
        W25_Read(addr + off, tmp, n);
        for (i = 0; i < n; i++) {
            if (tmp[i] != buf[off + i]) { break; }
        }
        if (i < n) {
            uint32_t retry;
            g_wv[0] = off + i;                 /* first mismatch offset */
            g_wv[1] = (uint32_t)buf[off + i];  /* expected */
            g_wv[2] = (uint32_t)tmp[i];        /* actual */
            for (retry = 0; retry < 3u; retry++) {
                dfm_delay_us(2000u);
                W25_Read(addr + off, tmp, n);
                for (i = 0; i < n; i++) {
                    if (tmp[i] != buf[off + i]) { break; }
                }
                if (i >= n) { break; }
                g_wv[3] = retry + 1;
            }
            if (i < n) { return W25_ERR_VERIFY_FAIL; }
        }
        off += n;
    }
    return W25_OK;
}

W25_Status_t W25_Write(uint32_t addr, const uint8_t *buf, uint32_t len)
{
    uint32_t a = addr & ~0xFFFu;
    uint32_t end = addr + len;
    W25_Status_t pst, vst;

    if (buf == 0 || len == 0u) { return W25_OK; }
    g_wsp[0] = 0x5A5A0040u;
    g_wsp[7] = 0x5A5A0046u;   /* build marker: identity addressing */
    while (a < end) {
        int est = dfm_erase_cmd(DFM_CMD_SE, a);
        g_wsp[1] = (uint32_t)est;
        if (est != 0) { return W25_ERR_TIMEOUT; }
        a += 0x1000u;
        WDT_FEED();
    }
    pst = W25_PageProgram(addr, buf, (uint16_t)((len > 0xFFFFu) ? 0xFFFFu : len));
    g_wsp[2] = (uint32_t)pst;
    g_wsp[3] = QSPI1->SR;
    dfm_delay_us(2000u);              /* write recovery before verify */
    vst = W25_Verify(addr, buf, len);
    g_wsp[4] = (uint32_t)vst;
    return vst;
}

W25_Status_t W25_WriteWithRetry(uint32_t addr, const uint8_t *buf, uint32_t len, uint8_t retry)
{
    W25_Status_t st = W25_ERR_TIMEOUT;
    while (retry--) {
        st = W25_Write(addr, buf, len);
        if (st == W25_OK) { break; }
        WDT_FEED();
    }
    return st;
}

/*---------------------------------------------------------------------------
 * Pre-erased streaming write (BLE .cu / OTA data blocks)
 *
 * The transfer protocol erases the destination before any data block is
 * accepted, so re-erasing the 4 KB sector for every 238-byte block (what
 * W25_Write() does) is both pointless and the dominant cost: one sector
 * erase is 45..400 ms, which limited the BLE transfer to about one block
 * per 5 s.  Here only the page program + read-back verify is done.
 *---------------------------------------------------------------------------*/
__HIGH_CODE
W25_Status_t W25_WriteStream(uint32_t addr, const uint8_t *buf, uint32_t len, uint8_t retry)
{
/* [V4.8.29] correctness counters for the fast streaming write */
volatile uint32_t g_ws_calls   = 0u;
volatile uint32_t g_ws_retries = 0u;
volatile uint32_t g_ws_fail    = 0u;

    W25_Status_t st = W25_ERR_TIMEOUT;

    /* [V4.8.29] correctness counters for the fast streaming write */
    g_ws_calls++;
    while (retry--) {
        st = W25_WriteNoErase(addr, buf, len);
        if (st == W25_OK) {
            dfm_delay_us(200u);      /* short settle before read-back */
            st = W25_Verify(addr, buf, len);
        }
        if (st == W25_OK) { break; }
        g_ws_retries++;
        WDT_FEED();
    }
    if (st != W25_OK) { g_ws_fail++; }
    return st;
}

W25_Status_t W25_SectorErase(uint32_t addr)
{
    return (dfm_erase_cmd(DFM_CMD_SE, addr) == 0) ? W25_OK : W25_ERR_TIMEOUT;
}

W25_Status_t W25_BlockErase64K(uint32_t addr)
{
    return (dfm_erase_cmd(DFM_CMD_BE64, addr) == 0) ? W25_OK : W25_ERR_TIMEOUT;
}

#if defined(BOOT_BUILD)
W25_Status_t W25_EraseArea(uint32_t start_addr, uint32_t end_addr)
{
    uint32_t a = start_addr & ~0xFFFu;
    if (end_addr < start_addr) { return W25_ERR_ADDR_OOB; }
    while (a <= end_addr) {
        if (W25_SectorErase(a) != W25_OK) { return W25_ERR_TIMEOUT; }
        if (a > 0xFFFFF000u) { break; }
        a += 0x1000u;
        WDT_FEED();
    }
    return W25_OK;
}
#else
W25_Status_t W25_EraseArea(uint32_t start_addr, uint32_t end_addr)
{
    uint32_t a = start_addr & ~0xFFFu;
    if (end_addr < start_addr) { return W25_ERR_ADDR_OOB; }

    /* [V4.31.0] 大范围擦除优先用 64KB 块擦 (0xD8): 64KB 块擦 ~150ms,
     * 等量扇区擦 (16 × 4KB) 要 ~600~640ms —— 大文件/OTA 预擦提速 4×。
     * 首尾不满 64KB 的部分仍用 4KB 扇区擦。 */
    while (a <= end_addr) {
        if ((a & 0xFFFFu) == 0u && (end_addr - a) >= 0xFFFFu) {
            if (W25_BlockErase64K(a) != W25_OK) { return W25_ERR_TIMEOUT; }
            a += 0x10000u;
        } else {
            if (W25_SectorErase(a) != W25_OK) { return W25_ERR_TIMEOUT; }
            a += 0x1000u;
        }
        if (a > 0xFFFFF000u) { break; }
        WDT_FEED();
    }
    return W25_OK;
}
#endif

W25_Status_t W25_EraseAreaWithRetry(uint32_t start_addr, uint32_t end_addr, uint8_t retry)
{
    W25_Status_t st = W25_ERR_TIMEOUT;
    while (retry--) {
        st = W25_EraseArea(start_addr, end_addr);
        if (st == W25_OK) { break; }
        WDT_FEED();
    }
    return st;
}

/* debug self-check: calibrated sequence using driver internals */
void W25_SelfCheck(void)
{
    static const uint8_t pat[8] = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88};
    uint8_t tmp[32];
    uint8_t id[3];
    uint8_t stream[16];
    int i;

    g_wsc[0] = 0x5A5A0030u;
    dfm_gpio();
    dfm_qspi_init();

    id[0] = 0; id[1] = 0; id[2] = 0;
    g_wsc[1] = (uint32_t)dfm_read_noaddr(DFM_CMD_JEDEC, id, 3u);
    g_wsc_id[0] = id[0]; g_wsc_id[1] = id[1]; g_wsc_id[2] = id[2];

    g_wsc[2] = (uint32_t)dfm_erase_cmd(DFM_CMD_SE, 0x200000u);

    for (i = 0; i < 8; i++) {
        stream[i * 2 + 0] = 0x00;
        stream[i * 2 + 1] = pat[i];
    }
    dfm_xfer(DFM_CMD_WE, 0, 0, 0, 0, 0);
    g_wsc[3] = (uint32_t)dfm_xfer(DFM_CMD_PROGRAM, 0x200000u, 1, stream, 0, 16u);
    g_wsc[4] = (uint32_t)dfm_wait_busy(500u);
    dfm_delay_us(5000);

    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    g_wsc[5] = (uint32_t)dfm_xfer(DFM_CMD_READ, 0x200000u, 1, 0, tmp, 32u);
    for (i = 0; i < 8; i++) { g_wsc_rd[i] = tmp[i * 2 + 1]; }
    g_wsc[6] = (uint32_t)tmp[0] | ((uint32_t)tmp[1] << 8) | ((uint32_t)tmp[2] << 16) | ((uint32_t)tmp[3] << 24);
    g_wsc[7] = QSPI1->SR;

    /* --- experiment: program at offsets 0/8/16/32 within page, then read 64B --- */
    g_wt[0] = 0x5A5A0050u;
    g_wt[1] = (uint32_t)dfm_erase_cmd(DFM_CMD_SE, 0x200000u);

    {
        uint8_t offs[4] = {0u, 8u, 16u, 32u};
        int k;
        for (k = 0; k < 4; k++) {
            int j;
            for (j = 0; j < 8; j++) {
                stream[j * 2 + 0] = 0x00;
                stream[j * 2 + 1] = (uint8_t)(0x90 + k * 0x10 + j);
            }
            dfm_xfer(DFM_CMD_WE, 0, 0, 0, 0, 0);
            g_wt[2 + k] = (uint32_t)dfm_xfer(DFM_CMD_PROGRAM,
                                             (0x200000u + offs[k]), 1, stream, 0, 16u);
            dfm_delay_us(4000u);
            dfm_wait_busy(500u);
        }
    }

    /* read raw 128 bytes from AR=0x400000 -> 64 flash bytes */
    {
        uint8_t raw128[128];
        int j;
        for (j = 0; j < 128; j++) { raw128[j] = 0; }
        g_wt[6] = (uint32_t)dfm_xfer(DFM_CMD_READ, 0x200000u, 1, 0, raw128, 128u);
        for (j = 0; j < 32; j++) { g_wsc_rd[j] = raw128[j * 2 + 1]; }
        for (j = 0; j < 32; j++) { g_wsc_rd[32 + j] = raw128[64 + j * 2 + 1]; }
    }
    g_wt[7] = 0x5A5A0051u;
}

/*===========================================================================
 * [V4.32.0-FEASIB] 写命令长度可行性探针 (台架, 默认不编译)
 *
 * 目的: 区分 "DFM 写数据长度 >16 原始字节失败" 是
 *   (a) 发送序列 bug (手册: 间接写模式首次写 DR 自动启动命令; 手动再写 START
 *       可能复位 FIFO/地址) 还是
 *   (b) DFM 硬件限制。
 * 做法: 单条 0x02 命令 + 不手动写 START + 32 位字写 DR + FLEVEL 流控,
 *       分别写 16/32/64/128/256/384/512 原始字节, 回读比对并计时。
 * 结果: g_wr_bench[k*7 + {0..6}] =
 *   {rawlen, cmd_ok, send_us, wip_ok, wip_us, mismatches, done_marker}
 *===========================================================================*/
#if !defined(BOOT_BUILD) && W25_WR_BENCH

/* g_wr_bench[case*7 + {0..6}] =
 *   {rawlen, mode, ok, send_us, wip_ok, wip_us, mismatches}
 *   mode 0 = 预填 16 原始字节 + 手动 START + 紧循环喂剩余
 *   mode 1 = 预填 30 原始字节 + 手动 START + 紧循环喂剩余
 */
volatile uint32_t g_wr_bench[12 * 7];
static uint8_t s_probe_raw[512] __attribute__((aligned(4)));
static uint8_t s_probe_rd[256] __attribute__((aligned(4)));

__HIGH_CODE
static int dfm_probe_program2(uint32_t addr, const uint8_t *raw, uint32_t rawlen, uint32_t mode)
{
    uint32_t ccr, i, j, t0, sr, lvl, prefill;

    QSPI1->CR &= ~QSPI_CR_START;
    QSPI1->SR = 0x1Fu;
    t0 = SYS_GetSysTickCnt();
    while ((QSPI1->SR & QSPI_SR_BUSY) != 0u && !W25_Timeout(t0, 50u)) { WDT_FEED(); }
    QSPI1->SR = 0x1Fu;

    ccr = (uint32_t)DFM_CMD_PROGRAM | QSPI_CCR_IMODE_0 | QSPI_CCR_ADMODE_0 |
          QSPI_CCR_ADSIZE_1 | QSPI_CCR_DMODE_0;
    QSPI1->CCR = ccr;
    QSPI1->DLR = rawlen - 1u;
    QSPI1->AR  = addr;

    prefill = (mode == 0u) ? 16u : 30u;
    if (prefill > rawlen) { prefill = rawlen; }
    for (j = 0u; j < prefill; j++) {
        QSPI_SendData8(QSPI1, raw[j]);
    }
    QSPI1->CR |= QSPI_CR_START;

    {
        uint32_t guard = 0u;
        while (j < rawlen) {
            sr = QSPI1->SR;
            if ((sr & QSPI_SR_TEF) != 0u) { QSPI1->SR = 0x1Fu; return 0; }
            lvl = (sr & QSPI_SR_FLEVEL) >> 8;
            if (lvl < 32u) {
                QSPI_SendData8(QSPI1, raw[j]);
                j++;
            } else if (++guard > 2000000u) {
                QSPI1->SR = 0x1Fu;
                return 0;
            } else {
                WDT_FEED();
            }
        }
    }
    for (i = 0u; i < 20000u; i++) {
        sr = QSPI1->SR;
        if ((sr & QSPI_SR_TCF) != 0u) { break; }
        if ((sr & QSPI_SR_TEF) != 0u) { QSPI1->SR = 0x1Fu; return 0; }
        WDT_FEED();
    }
    QSPI1->SR = 0x1Fu;
    return (i < 20000u) ? 1 : 0;
}

void W25_WrFeasBench(void)
{
    static const uint16_t lens[6] = {32u, 64u, 128u, 256u, 384u, 512u};
    uint32_t scratch = FLASH_OTA_START + 0x8000u;
    uint32_t k, m, i;

    g_wr_bench[0] = 0x57524245u;                 /* "WRBE" begin */

    for (k = 0u; k < 6u; k++) {
        for (m = 0u; m < 2u; m++) {
            uint32_t rawlen = lens[k];
            uint32_t useful = rawlen / 2u;
            uint32_t t0, t1, ok, bad = 0u;
            uint32_t base = (k * 2u + m) * 7u;

            for (i = 0u; i < rawlen; i += 2u) {
                s_probe_raw[i]      = 0x00u;
                s_probe_raw[i + 1u] = (uint8_t)(i * 7u + 13u);
            }
            (void)W25_SectorErase(scratch);
            dfm_xfer(DFM_CMD_WE, 0, 0, 0, 0, 0);
            t0 = SYS_GetSysTickCnt();
            ok = (uint32_t)dfm_probe_program2(scratch, s_probe_raw, rawlen, m);
            t1 = SYS_GetSysTickCnt();
            g_wr_bench[base + 0u] = rawlen;
            g_wr_bench[base + 1u] = m;
            g_wr_bench[base + 2u] = ok;
            g_wr_bench[base + 3u] = (t1 - t0) / 15u;

            if (ok != 0u) {
                t0 = SYS_GetSysTickCnt();
                g_wr_bench[base + 4u] = (uint32_t)dfm_wait_program_done();
                t1 = SYS_GetSysTickCnt();
                g_wr_bench[base + 5u] = (t1 - t0) / 15u;
            } else {
                g_wr_bench[base + 4u] = 0u;
                g_wr_bench[base + 5u] = 0xFFFFFFFFu;
            }

            for (i = 0u; i < useful; i++) { s_probe_rd[i] = 0; }
            W25_Read(scratch, s_probe_rd, useful);
            for (i = 0u; i < useful; i++) {
                if (s_probe_rd[i] != s_probe_raw[i * 2u + 1u]) { bad++; }
            }
            g_wr_bench[base + 6u] = bad;
            WDT_FEED();
        }
    }
    g_wr_bench[0] = 0x5752424Fu;                 /* "WRBO" done */
}
#endif /* !BOOT_BUILD && W25_WR_BENCH */
