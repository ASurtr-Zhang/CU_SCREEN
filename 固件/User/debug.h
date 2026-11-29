#ifndef __DEBUG_H__
#define __DEBUG_H__

#include "config.h"
#include <string.h>

/*===========================================================================
 * 故障呈现 (本版硬件没有 UART, 详见 config.h 的"调试输出"一节)
 *
 * 本模块只提供两样东西:
 *   1) 错误计数器 g_errors —— 唯一的机器可读故障出口, 心跳周期内若非零,
 *      由 ble_protocol.c 打包成 CMD=0x2A 上报 APP;
 *   2) 精确延时 Delay_Init/Delay_Us/Delay_Ms。
 *
 * ⚠ 本工程**没有日志层**: 没有 LOG_* 宏、没有日志等级、没有串口初始化。
 *   PB14 是芯片的 SWD 调试脚（引脚功能，不是串口），且**本板未引出**；
 *   引脚表里也没有其它空闲 UART 收发脚，
 *   所以不存在任何可用的串口输出通道, 日志代码只会在预处理期被整段丢弃。
 *   故障与状态改由这两条通道承担:
 *     · LCD 上电自检页 (display.c 的 LCD_ShowBootInfo / LCD_ShowOverTemp);
 *     · 错误计数器 g_errors (CMD=0x2A 上报)。
 *===========================================================================*/

/*---------------------------------------------------------------------------
 * 错误计数器 (全局共享, 上电由 ErrorCounters_Init() 清零)
 *
 * 每一项都必须是**真的会自增**的计数, 恒为 0 的字段没有意义 ——
 * 上电自检页与 CMD=0x2A 都直接读这些值。
 * ⚠ 例外: 末尾的 ble_supv_timeouts 是 R3-D R8 新增的"断链取证"计数,
 *   0x2A 的 9 字节载荷已满, 它**不参与** 0x2A/自检页的求和, 读点见字段注释。
 *---------------------------------------------------------------------------*/
typedef struct {
    uint32_t crc16_errors;         /* BLE 数据块 CRC16 校验失败 */
    uint32_t flash_write_errors;   /* 外置 Flash 写入/擦除失败 (非校验失败) */
    uint32_t flash_verify_errors;  /* 校验失败: 写后回读校验失败 + .cu/固件包完整性
                                    * (MD5 / OTA CRC32) 校验失败; B8-OTA 起还包含
                                    * bootloader 经 0x6000 状态页折算过来的回滚/
                                    * 重试/无固件事件 (见 ota.c 的 BootStatusConsume) */
    uint32_t ble_notify_fails;     /* 通知发送失败 (未连接/未订阅/内存不足) */
    uint32_t ota_crc32_fails;      /* bootloader 安装前暂存镜像 CRC32/descriptor
                                    * 复验失败 (B8-OTA 起经 0x6000 状态页折算) */
    uint32_t anim_load_fails;      /* .cu 头部/记录非法, 播放中止 */
    uint32_t file_size_rejects;    /* 文件超容量 / SN 与实测 Flash 档位不符 */
    uint32_t seq_gaps;             /* 数据块序号跳变 */
    uint32_t hard_faults;          /* 硬件异常 (HardFault) 次数 */
    /*------------------------------------------------------------------------
     * R3-D R8: 断开原因码的落点
     *
     * 0x2A 的 9 字节载荷已被上面 9 项占满, 没有一个"空闲字节"能塞进原因码;
     * 自检页也只在启动时画一次 (运行期断链后看不到)。因此这里只做两件事:
     *   · 每次 GAP_LINK_TERMINATED_EVENT 把 reason 存进
     *     g_ble_last_term_reason (WCH-Link 调试器可直接读, 0 = 尚未断开过);
     *   · 只对"监督超时"(HCI 0x08) 计一次数, 供统计/排故。
     * ⚠ 它**不参与** 0x2A 上报, 也不改变任何 APP 契约; 要让 APP 看见原因,
     *   需要协议扩展 (0x2A 加长或新命令), 属 APP 配合项 —— 见
     *   _audit/R1_SUMMARY.md §8.10 的 R3D-R8 条目。
     *----------------------------------------------------------------------*/
    uint32_t ble_supv_timeouts;    /* 监督超时断链次数 (linkTerminate.reason = 0x08) */
} ErrorCounters_t;

extern ErrorCounters_t g_errors;

/* 最近一次断链的 HCI reason (0x08=监督超时 / 0x13=对端主动 / 0x16=本机主动 ...);
 * 0 = 本次上电尚未发生过断链。R3-D R8 的调试器读点。 */
extern volatile uint8_t g_ble_last_term_reason;

void ErrorCounters_Init(void);

/*===========================================================================
 * 延时
 *   Delay_Init()  配置 sysTick 为 1/8 系统时钟自由计数, 供 Delay_Us/Ms 使用
 *   Delay_Us/Ms   基于 sysTick 计数, 比库里的 mDelayuS 更精确
 *===========================================================================*/
void Delay_Init(void);
void Delay_Us(uint32_t n);
void Delay_Ms(uint32_t n);

/*===========================================================================
 * 独立看门狗 (IWDG) 早期救援 / 周期喂狗  (根因修复)
 *
 * 背景: CH58x 的 IWDG_EN 是只读位 —— 看门狗一旦被启动就无法用软件关闭;
 *   WR_PROTECT 复位默认=1, 预分频若不改写就是默认 000b(/4) =>
 *   32kHz/4 计数、重装 4095, 超时仅约 0.51s。旧 SDK 的 IWDG_Enable()
 *   是"先 0xCCCC 启动、再解保护配置", 一旦配置没生效, 看门狗就永久停在
 *   0.51s 短超时状态(且跨复位保留) => 启动链(bootloader+app 初始化+自检页)
 *   永远跑不完, 表现为: 背光亮一下/屏无显示/BLE 连不上/整机像死机。
 *
 * 对策: bootloader 与 app 的 main() 第一条语句先调 WDT_Rescue():
 *   喂狗 -> 解保护 -> 预分频 /256 -> 重装 4095 (约 32.8s) -> 启动 -> 喂狗;
 *   并把喂狗塞进 Delay_Us/Delay_Ms 的等待循环(每 10ms 一次),
 *   这样任何长延时/长等待期间看门狗都不会超时。
 *===========================================================================*/
void WDT_Rescue(void);

/* 立即喂狗 (写 0xAAAA 不受写保护限制, 可在任意位置调用) */
#define WDT_FEED()      (R32_IWDG_KR = 0xAAAAu)

#endif /* __DEBUG_H__ */
