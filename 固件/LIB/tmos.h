/********************************** (C) COPYRIGHT *******************************
* File Name          : tmos.h
* Author             : wch
* Version            : V1.0
* Date               : 2016/04/12
* Description        : 
*******************************************************************************/



/******************************************************************************/
#ifndef __TMOS_H
#define __TMOS_H

#ifdef __cplusplus
extern "C"
{
#endif

#ifdef FLASH_ROM
#include "CH58xBLE_ROM.H"
#else
#include "CH58xBLE_LIB.H"
#endif
/*********************************************************************
 * GLOBAL MACROS
 */
#define INVALID_TIMER_ID                0xFF // Invalid timer id
#define TIMEOUT_TIMER_ID                0xFE // Timed out timer

#define TMOS_TASK_PROCESS_EVENT_TIME     (2)
#define EVENT_WAITING_OFFSET             (625)
#define LL_CONNECT_PROCESS_EVENT_TIME    (8)

extern bleConfig_t  ble;     //   define file
extern bleClockConfig_t bleClock_t;
extern bleClockConfig_t bleClock_t;
extern volatile uint8_t bleTaskSign;

#define TMOS_RAND_MAX                       0xFFFFFFFF
#define SYS_TIM_MAX_CNT                     0xFFFFFFFF
#define TMOS_TIME_VALID                     (30*1000*1000)  // N*clock

#ifndef __HIGH_CODE
#define __HIGH_CODE   __attribute__((section(".highcode")))
#endif
#ifndef __nop
#define __nop()    __asm__ volatile("nop")
#endif


__inline __attribute__((__always_inline__))
uint32_t TIM_625US_TO_SYS_CLK( uint32_t x )
{
    return ((((uint64_t)(x)*bleClock_t.ClockFrequency)+800)/(1000000/625));
}
__inline __attribute__((__always_inline__))
uint32_t TIM_SYS_CLK_TO_625US( uint32_t x )
{
    return (((uint64_t)(x)*1600)/bleClock_t.ClockFrequency);
}

__inline __attribute__((__always_inline__))
uint32_t SYS_A_SUB_B( uint32_t a, uint32_t b )
{
    if((a)>=(b)) return((a)-(b));
    else return((a) + (bleClock_t.ClockMaxCount - (b)));
}

__inline __attribute__((__always_inline__))
uint32_t SYS_A_ADD_B( uint32_t a, uint32_t b )
{
    uint64_t tmp;
    tmp= (uint64_t)(a) + (b);
    if(tmp>=bleClock_t.ClockMaxCount) tmp -= bleClock_t.ClockMaxCount;
    return( tmp );
}

#define GET_SYS_INTERRUPT(sta)       {sta = (*((volatile uint32_t *)0xE000E000))&((1<<21)|(1<<28));}
#define DISABLE_SYS_INTERRUPT( )     {(*((volatile uint32_t *)0xE000E180)) = ((1<<21)|(1<<28));asm("fence.i");}
#define ENABLE_SYS_INTERRUPT( sta )  {(*((volatile uint32_t *)0xE000E100)) = sta;}


/*********************************************************************
 * TYPEDEFS
 */
typedef void (*pfnCbTimer_t)( uint8_t *pData );
typedef uint32_t ( *pfnTimerGetCB)( void );
typedef bStatus_t ( *pfnProcessIrqCB)( uint32_t * );
//
typedef void  ( *pfnProcessCB)( void );

typedef struct
{
  tmosTaskID taskID; 
  uint8_t flag;
  tmosEvents events; 
  tmosTimer  timeload; 
  tmosTimer  timeout; 
  void * next;
}tmosTaskList_t;


typedef struct  tag_tmos_para
{
    uint8_t  idx;
    uint8_t  TaskCount;
    uint8_t  TaskMaxCount;
    uint32_t previousTaskTime;   //
    uint32_t SysClock;
} tmosPara_t;
extern tmosPara_t   gTmosPara;
extern tmosTaskList_t  *taskHead;
extern tmosEvents      *EventsArr;
// snv
extern bStatus_t tmos_snv_compact( void );
extern bStatus_t tmos_snv_write( tmosSnvId_t id, tmosSnvLen_t len, void *pBuf);
extern bStatus_t tmos_snv_read( tmosSnvId_t id, tmosSnvLen_t len, void *pBuf);
extern bStatus_t tmos_snv_clear( void );
extern void tmos_snv_notify( uint8_t flag );

// memory
extern void tmos_memory_init( void );
extern void *tmos_memory_allocate( uint16_t size, uint16_t flag );
extern void  tmos_memory_free( void *ptr );

// message
extern void tmos_msg_init( void );

//
extern void tmos_periodic_task_Init( void );

#define  tmos_ram_memcpy  tmos_memcpy

void *tmos_revmemcpy( void *dst, const void *src, uint32_t len );

tmosTaskList_t * tmosFindTask( tmosTaskID taskID, tmosEvents event );
/*
 *   This function is called to start a timer to expire in n  tmos system unit.
 *   When the timer expires, the calling task will get the specified event
 *   and the timer will be reloaded with the timeout value.
 */
bStatus_t tmos_start_reload_task( tmosTaskID taskID, tmosEvents event_id, tmosTimer time );

void TMOS_IrqProcessRegister( pfnProcessIrqCB processCB );

/*******************************************************************************
 * @fn          TMOS_Init
 *
 * @brief       Init TMOS.
 *
 * input parameters
 *
 * @param       id - task ID of TMOS layer
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
void TMOS_Init( void );

/*******************************************************************************
 * @fn          TMOS_CbTimerProcessEvent
 *
 * @brief       Used by BLE lib.
 *
 * input parameters
 *
 * @param       taskId - task ID of TMOS layer
 * @param       events - events already exist
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      result.
 */
tmosEvents TMOS_CbTimerProcessEvent( tmosTaskID taskId, tmosEvents events );

#ifdef __cplusplus
}
#endif

#endif
