#include "signal_boost.h"
#include "CH58x_common.h"
#include "config.h"
#include "ble_gatt.h"

volatile uint8_t g_signal_boost = 0u;      /* 调试器可�: 当前有效设置 */

static void sb_put_u32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
    p[2] = (uint8_t)((v >> 16) & 0xFFu);
    p[3] = (uint8_t)((v >> 24) & 0xFFu);
}

static uint32_t sb_get_u32(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

uint8_t SIGBOOST_Init(void)
{
    uint8_t rec[SIGBOOST_REC_SIZE];

    g_signal_boost = 0u;
    if (EEPROM_READ(SIGBOOST_DF_ADDR, rec, SIGBOOST_REC_SIZE) == 0u) {
        if (sb_get_u32(rec) == SIGBOOST_MAGIC &&
            (rec[4] == 0u || rec[4] == 1u) &&
            rec[5] == (uint8_t)(~rec[4])) {
            g_signal_boost = rec[4];
        }
    }
    return g_signal_boost;
}

uint8_t SIGBOOST_Get(void)
{
    return g_signal_boost;
}

uint8_t SIGBOOST_Set(uint8_t on)
{
    uint8_t rec[SIGBOOST_REC_SIZE];
    uint8_t back[SIGBOOST_REC_SIZE];
    uint8_t rc;

    on = on ? 1u : 0u;

    /* 先应用运行时 TX 功率; 落盘失败也不回滚 RAM 状� (用户当�可�) */
    BLE_SetTxPowerBoost(on);
    g_signal_boost = on;

    for (rc = 0u; rc < SIGBOOST_REC_SIZE; rc++) rec[rc] = 0u;
    sb_put_u32(rec, SIGBOOST_MAGIC);
    rec[4] = on;
    rec[5] = (uint8_t)(~on);

    if (EEPROM_ERASE(SIGBOOST_DF_ADDR, EEPROM_BLOCK_SIZE) != 0u) {
        return 1u;
    }
    if (EEPROM_WRITE(SIGBOOST_DF_ADDR, rec, SIGBOOST_REC_SIZE) != 0u) {
        return 1u;
    }
    if (EEPROM_READ(SIGBOOST_DF_ADDR, back, SIGBOOST_REC_SIZE) != 0u) {
        return 1u;
    }
    for (rc = 0u; rc < SIGBOOST_REC_SIZE; rc++) {
        if (back[rc] != rec[rc]) return 1u;
    }
    return 0u;
}
