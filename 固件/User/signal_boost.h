#ifndef __SIGNAL_BOOST_H__
#define __SIGNAL_BOOST_H__

#include <stdint.h>

/*
 * 信号增强模式 (APP "信号增强" 开关)
 *   - 关闭 (出厂默认): BLE TX = 0 dBm
 *   - 开启:           BLE TX = +7 dBm (WCH 库标准档最大)
 *
 * 设置保存在 Data-Flash 相对地址 0x3000 的独立页 (config.h 标注为空白页),
 * 与 SN/KEY/OTA/控制项快照均不重叠。页面 16B 记录:
 *   [0..3] magic "SGBT" = 0x54424753
 *   [4]    state 0/1
 *   [5]    ~state
 *   [6..15] 0
 */
#define SIGBOOST_DF_ADDR        0x3000u
#define SIGBOOST_MAGIC          0x54424753u   /* "SGBT" */
#define SIGBOOST_REC_SIZE       16u

/* 从 Data-Flash 读回设置 (上电时、BLE 初始化前调用) */
uint8_t SIGBOOST_Init(void);

/* 当前设置 (0/1) */
uint8_t SIGBOOST_Get(void);

/* 应用并落盘: 0=成功, 非 0=Data-Flash 写失败 (RAM 状态仍会更新) */
uint8_t SIGBOOST_Set(uint8_t on);

#endif /* __SIGNAL_BOOST_H__ */
