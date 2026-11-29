/********************************** (C) COPYRIGHT *******************************
* File Name          : tmos.c
* Author             : wch
* Version            : V1.01
* Date               : 2017/03/08
* Description        : 
*******************************************************************************/



/*******************************************************************************
 * include */
#include "tmos.h"
#include "ip_core.h"
#include "CH587SFR.h"
#include "CH58x_common.h"

/*********************************************************************
 * LOCAL VARIABLES
 */
tmosEvents      *EventsArr;
tmosTaskList_t  *taskHead;  //
pTaskEventHandlerFn *tasksArr;

pfnGetSysClock  fnGetClockCBs;
pfnTimerGetCB   pfnTimerCBs;
tmosEvents eventsClear;

pfnProcessCB    pfnIdleHandle;
pfnProcessIrqCB pfnIrqProcessHandle;

/*********************************************************************
 * GLOBLE type
 */
bleConfig_t  ble;
tmosPara_t   gTmosPara;
bleClockConfig_t bleClock_t;

/*********************************************************************
 * @fn      tmos_memcpy
 *
 * @brief   Generic memory copy.
 *
 * @param   dst - destination address
 * @param   src - source address
 * @param   len - number of bytes to copy
 *
 * @return  none
 */
__HIGH_CODE
void tmos_memcpy( void *pDst, const void *pSrc, uint32_t len )
{
    if( pDst == 0 || pSrc == 0 || len == 0 ) return;
    __asm volatile("mcpy %2, %0, %1" : "+r"(pSrc), "+r"(pDst) : "r"((uint8_t *)pSrc + len) : "memory");
}

__HIGH_CODE
void tmos_memset( void * pDst, uint8_t Value, uint32_t len )
{
    uint8_t *dst;
	if( pDst == 0 || len == 0 ){
	  return;
	}
	dst = (uint8_t*)pDst;
	do{
		*dst++ = Value;
	}while(--len);
}

__HIGH_CODE
uint32_t tmos_strlen( char *pString )
{
    uint32_t len;
    for( len=0;*pString != 0;len++) pString++;
    return len;
}

/*********************************************************************
 * @fn      tmos_memcmp
 *
 * @brief   Generic memory compare.
 *
 * @param   src1 - source 1 address
 * @param   src2 - source 2 address
 * @param   len - number of bytes to compare
 *
 * @return  TRUE - same, FALSE - different
 */
__HIGH_CODE
BOOL tmos_memcmp( const void  *src1, const void  *src2, uint32_t len )
{
    const uint8_t *pSrc1;
    const uint8_t *pSrc2;
    if( src1 == 0 || src2 == 0 || len == 0 ){
        return TRUE;
    }
    pSrc1 = (uint8_t*)src1;
    pSrc2 = (uint8_t*)src2;
    do{
        if( *pSrc1++ != *pSrc2++ ){
            return FALSE;
        }
    }while( --len );
    return TRUE;
}

/*********************************************************************
 * @fn      tmos_revmemcpy
 *
 * @brief   Generic reverse memory copy.  Starts at the end of the
 *   source buffer, by taking the source address pointer and moving
 *   pointer ahead "len" bytes, then decrementing the pointer.
 *
 *   Note: This function differs from the standard memory copy, since
 *         it returns the pointer to the next destination uint8. The
 *         standard memory copy returns the original destination address.
 *
 * @param   dst - destination address
 * @param   src - source address
 * @param   len - number of bytes to copy
 *
 * @return  pointer to end of destination buffer
 */
__HIGH_CODE
void *tmos_revmemcpy( void *dst, const void *src, uint32_t len )
{
    uint8_t *pDst;
    const uint8_t *pSrc;

    pSrc = (uint8_t *)src;
    pSrc += (len-1);
    pDst = (uint8_t *)dst;
    while ( len-- ){
        *pDst++ = *pSrc--;
    }
    return ( pDst );
}

/*********************************************************************
 * @fn      tmos_isbufset
 *
 * @brief
 *
 *   Is all of the array elements set to a value?
 *
 * @param   pBuf - buffer to check
 * @param   val - value to check each array element for
 * @param   len - length to check
 *
 * @return  TRUE if all "val"
 *          FALSE otherwise
 */
__HIGH_CODE
BOOL tmos_isbufset( uint8_t *pBuf, uint8_t val, uint32_t len )
{
    if ( pBuf == 0 || len == 0 ){
        return ( FALSE );
    }
    do{
        if( *pBuf++ != val ){
            return ( FALSE );
        }
    }while(--len);
    return ( TRUE );
}

/*******************************************************************************
 * @fn          clockGetHSEValue
 *
 * @brief       ble connection time management
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      time£¨32us£©.
 */
__HIGH_CODE
static uint32_t clockGetHSEValue( void )
{
    uint32_t sys_clk;
    uint32_t int_sta;

    int_sta = gptrLLEReg->LLEINTMASK.RegVal;;
    gptrLLEReg->LLEINTMASK.RegVal = int_sta&(~(RB_WRITE_TIM6_INT));
    sys_clk = ((gTmosPara.SysClock<<26)|((SYS_TIM_MAX_CNT-gptrLLEReg->LLETMR6COUNTER)>>6));
    gptrLLEReg->LLEINTMASK.RegVal = int_sta;
    return sys_clk;
}

/*******************************************************************************
 * @fn          TMOS_TimerInit
 *
 * @brief
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      bStatus_t.
 */
bStatus_t TMOS_TimerInit( bleClockConfig_t *pClockConfig )
{
    if( pClockConfig )
    {
        if( !pClockConfig->getClockValue || !pClockConfig->ClockMaxCount ||\
          !pClockConfig->ClockFrequency || !pClockConfig->ClockAccuracy  ){
            return FAILURE;
        }
        tmos_memcpy( &bleClock_t,pClockConfig,sizeof(bleClockConfig_t) );
    }
    else
    {
        gTmosPara.SysClock = 0;
        bleClock_t.ClockFrequency = 1000000/32;
        bleClock_t.ClockAccuracy = 50;
        bleClock_t.ClockMaxCount = SYS_TIM_MAX_CNT;
        bleClock_t.getClockValue = clockGetHSEValue;
        gptrLLEReg->LLETMR6COUNTER = SYS_TIM_MAX_CNT;
    }
    fnGetClockCBs = bleClock_t.getClockValue;
    return 0;
}


/*******************************************************************************
 * @fn          tmos_idle_process
 *
 * @brief       .
 *
 * input parameters
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
__HIGH_CODE
void tmos_idle_process( void )
{
    uint32_t sleepTime,sleepTrig;
    if( ble.idleCB)
    {
        if( gTmosPara.previousTaskTime == 0 || gBleIPPara.ResetState)  return;
        for( int i=0;i<gTmosPara.TaskCount;i++ )
        {
            if( EventsArr[i] ) return;
        }
        // idle mode
        if( gBleIPPara.linkLayerStates || bleTaskSign )
        {
            sleepTime = gTmosPara.previousTaskTime;
            sleepTrig = SYS_A_ADD_B( fnGetClockCBs(), sleepTime );
            if( !sleepTrig ) sleepTrig = bleClock_t.ClockMaxCount;
            ble.idleCB( sleepTrig, 0 );
        }
        // sleep mode
        else 
        {
            sleepTime = gTmosPara.previousTaskTime;
            if( R32_RTC_TRIG1 ){
                sleepTime = MIN( SYS_A_SUB_B( R32_RTC_TRIG1, fnGetClockCBs() ),sleepTime);
            }
            if( sleepTime == bleClock_t.ClockMaxCount ){
                sleepTrig = SYS_A_ADD_B( fnGetClockCBs(), bleClock_t.ClockMaxCount - TMOS_TIME_VALID );
            }
            else{
                sleepTrig = SYS_A_ADD_B( fnGetClockCBs(), sleepTime );
            }
            if( !sleepTrig ) sleepTrig = bleClock_t.ClockMaxCount;
            if( gBleIPPara.linkLayerStates || bleTaskSign )  return;
            if( !ble.idleCB( sleepTrig, 1 ) ){
                IP_WakeUpRegInit( );
            }
        }
    }
}

/*******************************************************************************
 * @fn          tmos_proces_system_time
 *
 * @brief       .
 *
 * input parameters
 *
 * @param       ticks - x(625us)
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
__HIGH_CODE
static void tmos_proces_system_time( void )
{
    // update task time
    uint32_t time_clk,time_val;
    tmosTaskList_t *srchTimer;
    tmosTaskList_t *prevTimer;
    tmosTaskList_t *freeTask=0;

    srchTimer = taskHead;
    prevTimer = 0;
    do{
        if( !srchTimer->events ){
            if ( !prevTimer ){
                taskHead = srchTimer->next;
            }
            else{
                prevTimer->next = srchTimer->next;
            }
            freeTask = srchTimer;
            srchTimer = srchTimer->next;
            tmos_memory_free( freeTask );
        }
        else{
            time_clk = fnGetClockCBs( );
            time_val = SYS_A_SUB_B( time_clk,srchTimer->timeout );
            if( time_val < TMOS_TIME_VALID ){
                tmos_set_event( srchTimer->taskID,srchTimer->events );
                if( srchTimer->timeload ){
                    srchTimer->timeout = SYS_A_ADD_B( srchTimer->timeout,srchTimer->timeload);
                    prevTimer = srchTimer;
                    srchTimer = srchTimer->next;
                }
                else{
                    if ( !prevTimer  ){
                        taskHead = srchTimer->next;
                    }
                    else{
                        prevTimer->next = srchTimer->next;
                    }
                    freeTask = srchTimer;
                    srchTimer = srchTimer->next;
                    tmos_memory_free( freeTask );
                }
            }
            else{
                if( ble.idleCB ){
                    time_val = SYS_A_SUB_B( srchTimer->timeout, time_clk);
                    if( gTmosPara.previousTaskTime > time_val ) gTmosPara.previousTaskTime = time_val;
                }
                prevTimer = srchTimer;
                srchTimer = srchTimer->next;
            }
        }
    }while(srchTimer);
    if( gTmosPara.previousTaskTime <= TMOS_TASK_PROCESS_EVENT_TIME ){
        gTmosPara.previousTaskTime = 0;
    }
}

/*******************************************************************************
 * @fn          tmosFindTask
 *
 * @brief       .
 *
 * input parameters
 *
 * @param       taskID.
 * @param       event.
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
__HIGH_CODE
tmosTaskList_t * tmosFindTask( tmosTaskID taskID, tmosEvents event )
{
    tmosTaskList_t *srchTask;
    uint32_t int_sta;

    GET_SYS_INTERRUPT(int_sta);
    DISABLE_SYS_INTERRUPT();
    // Head of the task list
    srchTask = taskHead;
    // Stop when found or at the end
    while ( srchTask )
    {
        if ( srchTask->events == event && srchTask->taskID == taskID ) break;
        // Not this one, check another
        srchTask = srchTask->next;
    }
    ENABLE_SYS_INTERRUPT(int_sta);
    return ( srchTask );
}

/*******************************************************************************
 * @fn          tmos_set_event
 *
 * @brief       enable immediately process a task.
 *
 * input parameters
 *
 * @param       taskID
 * @param       event
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      status.
 */
__HIGH_CODE
bStatus_t tmos_set_event( tmosTaskID taskID, tmosEvents event )
{
    if( taskID < gTmosPara.TaskCount )
    {
        uint32_t int_sta;

        GET_SYS_INTERRUPT(int_sta);
        DISABLE_SYS_INTERRUPT();
        EventsArr[taskID] |= event;
        gTmosPara.previousTaskTime = 0;
        ENABLE_SYS_INTERRUPT(int_sta);
        return SUCCESS;
    }
    return INVALID_TASK;
}

__HIGH_CODE
tmosEvents tmos_get_event( tmosTaskID taskID )
{
    if( taskID < gTmosPara.TaskCount )
    {
        return EventsArr[taskID];
    }
    return 0;
}

/*******************************************************************************
 * @fn          tmos_clear_event
 *
 * @brief       This function is called to clear the event flags for a task. 
 *              The event passed in is masked out of the task's event variable.
 *
 * input parameters
 *
 * @param       taskID - receiving tasks ID
 * @param       event - what event to clear
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      status.
 */
__HIGH_CODE
bStatus_t tmos_clear_event( tmosTaskID taskID, tmosEvents event )
{
    if( taskID < gTmosPara.TaskCount )
    {
        uint32_t int_sta;

        GET_SYS_INTERRUPT(int_sta);
        DISABLE_SYS_INTERRUPT();
        EventsArr[taskID] &= ~(event);   // Clear the event bit(s)
        ENABLE_SYS_INTERRUPT(int_sta);
        return ( SUCCESS );
    }
    return ( INVALID_TASK );
}

/*******************************************************************************
 * @fn          tmos_start_task
 *
 * @brief       Add a task to the list.
 *
 * input parameters
 *
 * @param       taskID
 * @param       event
 * @param       timeout
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      status.
 */
__HIGH_CODE
BOOL tmos_start_task( tmosTaskID taskID, tmosEvents event, tmosTimer timeout )
{
	tmosTaskList_t *newTask;
	tmosTaskList_t *srchTimer;
    uint32_t int_sta;


	// id valid
	if( taskID >= gTmosPara.TaskCount || !fnGetClockCBs ){
        return ( FALSE );
	}
    if( TIM_625US_TO_SYS_CLK(timeout) > (bleClock_t.ClockMaxCount-TMOS_TIME_VALID)  ){
        return ( FALSE );
    }
	timeout = SYS_A_ADD_B( fnGetClockCBs( ), TIM_625US_TO_SYS_CLK(timeout) );
	if( (newTask = tmosFindTask(taskID,event)) ){
	    GET_SYS_INTERRUPT(int_sta);
	    DISABLE_SYS_INTERRUPT();
		// this event already set
		newTask->timeout = timeout;    		// renew the time
        ENABLE_SYS_INTERRUPT(int_sta);
	}
	else{
	    // New Timer
	    newTask = (tmosTaskList_t *)tmos_memory_allocate( sizeof( tmosTaskList_t ),0xFF00|(taskID) );
		if( newTask == 0 ){
//			if( ble.staCB ) ble.staCB( ERR_LIB_STA_TASK_START, taskID);
			return FALSE;
		}
        GET_SYS_INTERRUPT(int_sta);
        DISABLE_SYS_INTERRUPT();
		if( taskHead == 0 ){
			// first event
			taskHead = newTask; 			                              
		}
		else{
			// Find end of queue
			srchTimer = taskHead;
			while ( srchTimer->next ) srchTimer = srchTimer->next;		   // Stop at the last record
			// Add timer to end of queue
			srchTimer->next = newTask;                                    // Add to the list
		}
		// initiate timer
		newTask->next = 0;
		newTask->timeout = timeout;
		newTask->events = event;
		newTask->taskID = taskID;
		newTask->flag   = 1;
		newTask->timeload = 0;
	    ENABLE_SYS_INTERRUPT(int_sta);
	}
	return TRUE;
}

/*********************************************************************
 * @fn      tmos_start_reload_task
 *
 * @brief
 *
 *   This function is called to start a timer to expire in n mSecs.
 *   When the timer expires, the calling task will get the specified event
 *   and the timer will be reloaded with the timeout value.
 *
 * @param   taskID - task id to set timer for
 * @param   event_id - event to be notified with
 * @param   timeout_value - in milliseconds.
 *
 * @return  SUCCESS, or NO_TIMER_AVAIL.
 */
__HIGH_CODE
bStatus_t tmos_start_reload_task( tmosTaskID taskID, tmosEvents event_id, tmosTimer time )
{
    tmosTaskList_t *newTimer;
    uint32_t int_sta;

    tmos_start_task( taskID, event_id, time );
    newTimer = tmosFindTask( taskID, event_id );
    if ( newTimer ){
        GET_SYS_INTERRUPT(int_sta);
        DISABLE_SYS_INTERRUPT();
        newTimer->timeload = TIM_625US_TO_SYS_CLK(time);   // Load the reload timeout value
        ENABLE_SYS_INTERRUPT(int_sta);
    }
    return ( (newTimer != 0) ? SUCCESS : NO_TIMER_AVAIL );
}

/*******************************************************************************
 * @fn          tmos_stop_task
 *
 * @brief       This function is called to stop a timer that has already been started.
 *              If ZSUCCESS, the function will cancel the timer and prevent the event
 *              associated with the timer from being set for the calling task.

 *
 * input parameters
 *
 * @param       taskID - task id of timer to stop
 * @param       event - identifier of the timer that is to be stopped
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      SUCCESS or INVALID_EVENT_ID
 */
__HIGH_CODE
bStatus_t tmos_stop_task( tmosTaskID taskID, tmosEvents event )
{
    tmosTaskList_t *foundTimer;
    uint32_t int_sta;

    GET_SYS_INTERRUPT(int_sta);
    DISABLE_SYS_INTERRUPT();
    // Find the timer to stop
    foundTimer = tmosFindTask( taskID, event );
    if ( foundTimer ){
        foundTimer->events = 0;
    }
    tmos_clear_event( taskID,event );
    if( taskID == gTmosPara.idx ){
        eventsClear |= event;
    }
    ENABLE_SYS_INTERRUPT(int_sta);
    return ( (foundTimer != 0) ? SUCCESS : INVALID_EVENT_ID );
}

/*******************************************************************************
 * @fn          tmos_get_task_timer
 *
 * @brief       
 *
 * input parameters
 *
 * @param       taskID - task id of timer to stop
 * @param       event - identifier of timer to be checked
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      the timer's tick count if found, zero otherwise.
 */
tmosTimer tmos_get_task_timer( tmosTaskID taskID, tmosEvents event )
{
	tmosTimer time;
    tmosTaskList_t *foundTimer;

    time=0;
    foundTimer = tmosFindTask( taskID, event );
    if ( foundTimer ){
        time = SYS_A_SUB_B( foundTimer->timeout, fnGetClockCBs() );
        if(time >= (bleClock_t.ClockMaxCount-TMOS_TIME_VALID) ){
            time = 0;
        }
        else{
            time = TIM_SYS_CLK_TO_625US(time);
        }
    }
    return time;
}

/**
 * @brief   interrupt handler.
 *
 * @param   None
 *
 * @return  None
 */
__HIGH_CODE
bStatus_t TMOS_TimerIRQHandler( uint32_t *time )
{
    if( pfnIrqProcessHandle ) return pfnIrqProcessHandle(time);
    return 0xFF;
}
__HIGH_CODE
void TMOS_IrqProcessRegister( pfnProcessIrqCB processCB )
{
    pfnIrqProcessHandle = processCB;
}

/*******************************************************************************
 * @fn          TMOS_ProcessEventRegister
 *
 * @brief
 *
 * input parameters
 *
 * @param       id.
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
tmosTaskID TMOS_ProcessEventRegister( pTaskEventHandlerFn eventCb )
{
    uint8_t taskid = gTmosPara.TaskCount;

    if( gTmosPara.TaskCount < gTmosPara.TaskMaxCount ){
        tasksArr[gTmosPara.TaskCount++] = eventCb;
        return taskid;
    }
    return INVALID_TIMER_ID;
}

/*******************************************************************************
 * @fn          TMOS_SystemProcess
 *
 * @brief       system task process.
 *
 * input parameters
 *
 * @param       size - size of allocate memory
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
__HIGH_CODE
void TMOS_SystemProcess( void )
{
    do{
        /* Task is highest priority that is ready.  */
        if( EventsArr[gTmosPara.idx] ) break;
    }while( ++gTmosPara.idx < gTmosPara.TaskCount );
    if( gTmosPara.idx < gTmosPara.TaskCount )
    {
        tmosEvents eventsOld;
        tmosEvents eventsNew;
        eventsOld = EventsArr[gTmosPara.idx];
        EventsArr[gTmosPara.idx] = 0;
        eventsClear = 0;
        eventsNew = (tasksArr[gTmosPara.idx])( gTmosPara.idx, eventsOld );
        eventsNew &= ~eventsClear;
        EventsArr[gTmosPara.idx] |= eventsNew;
        if(gTmosPara.idx) gTmosPara.idx++;
    }
    if( gTmosPara.idx >= gTmosPara.TaskCount )
    {
        gTmosPara.idx = 0;
        if( fnGetClockCBs )
        {
            gTmosPara.previousTaskTime = bleClock_t.ClockMaxCount;
            if( taskHead  ){
                tmos_proces_system_time( );
                if(pfnIdleHandle) pfnIdleHandle( );
            }
        }
    }
}

/*******************************************************************************
 * @fn          TMOS_Init
 *
 * @brief       This is the TMOS initialization routine.
 *
 * input parameters
 *
 * @param       id.
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
void TMOS_Init( void )
{
    taskHead = 0;
    pfnTimerCBs = 0;
    fnGetClockCBs=0;
    tmos_memset( &gTmosPara, 0, sizeof(gTmosPara) );
    tmos_memory_init( );
    gTmosPara.TaskMaxCount = 3+7+4+((ble.PeripheralNumber + ble.CentralNumber)*3);
    if( gTmosPara.TaskMaxCount < 64 ) gTmosPara.TaskMaxCount = 64;
    tasksArr = tmos_memory_allocate( ((sizeof(tmosEvents) + sizeof(uint32_t))*gTmosPara.TaskMaxCount),0x0001 );
    if( !tasksArr ) return;
    tmos_memset( tasksArr,0,(sizeof(tmosEvents) + sizeof(uint32_t))*gTmosPara.TaskMaxCount );
    EventsArr = (tmosEvents *)(tasksArr + gTmosPara.TaskMaxCount);
    tmos_msg_init();
    tmos_periodic_task_Init();
    pfnIdleHandle = tmos_idle_process;
}

/*******************************************************************************
 * @fn          TMOS_GetSystemClock
 *
 * @brief       TMOS system clock
 *
 * @return      Clock.
 */
uint32_t TMOS_GetSystemClock( void )
{
    static  uint32_t accumulatedCount,previousTick;
    uint32_t  time2,ticks=0;

    time2 = TIM_SYS_CLK_TO_625US( bleClock_t.getClockValue( ) );
    if( previousTick != time2 ){
      if( time2 > previousTick ){
        ticks = time2 - previousTick;
      }
      else{
        ticks = TIM_SYS_CLK_TO_625US(bleClock_t.ClockMaxCount) - previousTick + time2;
      }
      previousTick = time2;
    }
    accumulatedCount += ticks;
    return(accumulatedCount);
} 
/******************************** endfile @ tmos ******************************/
