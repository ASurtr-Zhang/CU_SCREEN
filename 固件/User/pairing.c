/*===========================================================================
 * BLE pairing model V2 (headphone-like claim) — see pairing.h.
 *
 * Design notes:
 *   - The chip has no persistent "paired phone MAC" record; Android central
 *     addresses rotate (RPA), so a MAC whitelist would break after ~15 min.
 *     Instead we use standard BLE SMP bonding: the bond record (LTK/IRK) is
 *     stored by the stack in DataFlash SNV (see BLE_SNV_ADDR), and the link
 *     is only usable after it becomes encrypted.
 *   - Pairing mode == no bond stored. Claim == first bond saved.
 *   - GATT write/CCCD permissions are GATT_PERMIT_ENCRYPT_WRITE, so even the
 *     ~3 s before the timeout an unencrypted phone cannot send commands.
 *   - Re-pair clears all bonds (GAPBOND_ERASE_ALLBONDS) and soft-resets, so
 *     the next boot sees bond_count == 0 and enters PAIRING again.
 *===========================================================================*/
#include "config.h"
#include "pairing.h"
#include "ble_gatt.h"
#include "display.h"
#include "animation.h"
#include "CH58xBLE_LIB.h"

/* UI transition requests, consumed by PAIR_Maintain() in the main loop
 * (LCD/ANIM operations must not run inside the TMOS callback). */
#define PAIR_UI_NONE   0u
#define PAIR_UI_ENTER  1u   /* show PAIRING page (stop animation)        */
#define PAIR_UI_LEAVE  2u   /* claim done: resume animation / NO FILES   */

static uint8_t  s_pairing = 1u;          /* default: claimable until stack says otherwise */
static uint8_t  s_bonded  = 0u;
static uint8_t  s_link_up = 0u;
static uint8_t  s_link_auth = 0u;
static uint8_t  s_ui_req = PAIR_UI_NONE;
static uint8_t  s_adv_dirty = 1u;        /* refresh bond mode + adv data in main loop */
static uint16_t s_conn = GAP_CONNHANDLE_INIT;
static uint32_t s_link_tick = 0u;
static uint32_t s_bond_poll_tick = 0u;
static uint8_t  s_reset_step = 0u;      /* 0=idle, 1=wait, 2=reset */
static uint32_t s_reset_tick = 0u;
static uint32_t s_sec_req_tick = 0u;

/* Debug counters readable with WCH-Link/OpenOCD (V7.0.0 bring-up). */
volatile uint32_t g_pair_dbg_maintain = 0u;   /* PAIR_Maintain() calls            */
volatile uint32_t g_pair_dbg_ready = 0u;      /* PAIR_OnBleReady() calls         */
volatile uint32_t g_pair_dbg_adv = 0u;        /* BLE_UpdatePairingAdv() calls    */
volatile uint32_t g_pair_dbg_state = 0xFFFFFFFFu; /* last GAP state value        */
volatile uint32_t g_pair_dbg_state_cnt = 0u;  /* GAP state callback calls        */
volatile uint32_t g_pair_dbg_adv_state = 0xFFFFFFFFu; /* last GAPROLE_STATE read  */
volatile uint32_t g_pair_dbg_pairstate_cnt = 0u;
volatile uint32_t g_pair_dbg_pairstate_last = 0xFFFFFFFFu; /* (state<<8)|status */
volatile uint32_t g_pair_dbg_auth_kills = 0u;
volatile uint32_t g_pair_dbg_bond_count = 0xFFu;
volatile uint32_t g_pair_dbg_cfg_bonding = 0xFFFFFFFFu;
volatile uint32_t g_pair_dbg_cfg_iocap = 0xFFFFFFFFu;
volatile uint32_t g_pair_dbg_cfg_pairmode = 0xFFFFFFFFu;
volatile uint32_t g_pair_dbg_cfg_mitm = 0xFFFFFFFFu;
volatile uint32_t g_pair_dbg_live_bond = 0xFFFFFFFFu;
volatile uint32_t g_pair_dbg_pairmode_applied = 0xFFFFFFFFu;
volatile uint32_t g_pair_dbg_autofail_applied = 0xFFFFFFFFu;


/*---------------------------------------------------------------------------
 * Bond count from the stack (0 when NV has no valid bond).
 *---------------------------------------------------------------------------*/
uint8_t PAIR_GetBondCount(void)
{
    uint8_t cnt = 0u;
    if (GAPBondMgr_GetParameter(GAPBOND_BOND_COUNT, &cnt) != SUCCESS) {
        return 0u;
    }
    return cnt;
}

/*---------------------------------------------------------------------------
 * State accessors
 *---------------------------------------------------------------------------*/
uint8_t PAIR_IsPairingMode(void)
{
    return s_pairing;
}

uint8_t PAIR_IsLinkAuthorized(void)
{
    return s_link_auth;
}

/*---------------------------------------------------------------------------
 * Called once from ble_gatt.c when GAPROLE_STARTED arrives.
 *---------------------------------------------------------------------------*/
void PAIR_OnBleReady(void)
{
    uint8_t bondCount;

    g_pair_dbg_ready++;
    bondCount = PAIR_GetBondCount();
    g_pair_dbg_bond_count = bondCount;

    s_bonded  = (bondCount > 0u) ? 1u : 0u;
    s_pairing = (s_bonded == 0u) ? 1u : 0u;

    /* The bond manager is (re)initialised by GAPRole_PeripheralStartDevice();
     * re-apply our SMP parameters now that the role has started. */
    BLE_ApplyBondParams();
    BLE_SetBondingAllowed(s_pairing);
    {
        uint8_t rb = 0u;
        (void)GAPBondMgr_GetParameter(GAPBOND_PERI_BONDING_ENABLED, &rb);
        g_pair_dbg_cfg_bonding = rb;
        (void)GAPBondMgr_GetParameter(GAPBOND_PERI_IO_CAPABILITIES, &rb);
        g_pair_dbg_cfg_iocap = rb;
        (void)GAPBondMgr_GetParameter(GAPBOND_PERI_PAIRING_MODE, &rb);
        g_pair_dbg_cfg_pairmode = rb;
        (void)GAPBondMgr_GetParameter(GAPBOND_PERI_MITM_PROTECTION, &rb);
        g_pair_dbg_cfg_mitm = rb;
    }


    /* Bond-mode + advertising refresh is deferred to PAIR_Maintain(): doing
     * GAPRole/GAPBondMgr SetParameter inside a TMOS state callback is risky
     * and the marker only needs to be on air before the next scan. */
    s_adv_dirty = 1u;

    /* Fresh/unclaimed device: show PAIRING page instead of the animation. */
    s_ui_req = (s_pairing != 0u) ? PAIR_UI_ENTER : PAIR_UI_NONE;
}

/*---------------------------------------------------------------------------
 * Link lifecycle.
 *---------------------------------------------------------------------------*/
void PAIR_OnLinkEstablished(uint16_t connHandle)
{
    s_conn      = connHandle;
    s_link_up   = 1u;
    s_link_auth = 0u;
    s_link_tick = SYS_GetSysTickCnt();

    /* Claimed device: ask the central to encrypt with the stored bond.
     * PAIRING mode: the APP calls createBond() itself; sending a peripheral
     * Security Request at the same time collides with that pairing attempt
     * (seen as SMP repeated-attempt/confirm failures), so skip it here. */
    if (s_pairing == 0u) {
        (void)GAPBondMgr_PeriSecurityReq(connHandle);
    }
}

void PAIR_OnLinkDown(void)
{
    s_link_up   = 0u;
    s_link_auth = 0u;
    s_conn      = GAP_CONNHANDLE_INIT;
}

void PAIR_OnEncrypted(void)
{
    if (s_link_up != 0u) {
        s_link_auth = 1u;
    }
}

void PAIR_OnPairState(uint16_t connHandle, uint8_t state, uint8_t status)
{
    g_pair_dbg_pairstate_cnt++;
    g_pair_dbg_pairstate_last = ((uint32_t)state << 8) | (uint32_t)status;
    (void)connHandle;

    /* status == 0 (SUCCESS) is the only success code for both COMPLETE and
     * BONDED/BOND_SAVED states. */
    if (status != 0u) {
        return;
    }

    if ((state == GAPBOND_PAIRING_STATE_COMPLETE) && (s_link_up != 0u)) {
        s_link_auth = 1u;                /* encrypted link: commands allowed */
    }

    if ((state == GAPBOND_PAIRING_STATE_BONDED) ||
        (state == GAPBOND_PAIRING_STATE_BOND_SAVED)) {
        s_link_auth = 1u;
        s_bonded    = 1u;

        if (s_pairing != 0u) {
            /* First bond = claim.  Leave PAIRING mode immediately: a second
             * phone must never be able to bond while this one is connected. */
            s_pairing   = 0u;
            s_adv_dirty = 1u;
            s_ui_req    = PAIR_UI_LEAVE;
        }
    }
}

/*---------------------------------------------------------------------------
 * Re-pair / forget.  Never returns.
 *---------------------------------------------------------------------------*/
static void PAIR_EraseBondsAndReset(void)
{
    /* Deferred, link-safe factory reset:
     *   1) advertise OFF and disconnect any active link
     *   2) erase stack bonds AND the whole BLE SNV sector (relative 0x1000)
     *   3) soft-reset so the next boot reads 0 bonds -> PAIRING mode
     * Erasing the whole 4 KB sector (instead of only the stack bond list)
     * removes corrupt/stale bond records that otherwise make the next
     * encryption fail with SMP_CONFIRM_VALUE_FAILED (phone: PIN/key wrong). */
    if (s_reset_step != 0u) {
        return;                     /* sequence already running */
    }
    s_reset_step = 1u;
    s_reset_tick = SYS_GetSysTickCnt();
}
void PAIR_RequestRepair(void)
{
    PAIR_EraseBondsAndReset();
}

void PAIR_ForgetAndReset(void)
{
    PAIR_EraseBondsAndReset();
}

/*---------------------------------------------------------------------------
 * Main-loop maintenance.
 *---------------------------------------------------------------------------*/
void PAIR_Maintain(void)
{
    uint32_t now;

    g_pair_dbg_maintain++;

    /* 0-a) Deferred factory reset (5 clicks / APP forget). */
    if (s_reset_step != 0u) {
        now = SYS_GetSysTickCnt();
        if (s_reset_step == 1u) {
            uint8_t disable = FALSE;
            (void)GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &disable);
            if (s_link_up != 0u) {
                s_link_auth = 0u;
                s_link_up   = 0u;
                (void)GAPRole_TerminateLink(s_conn);
            }
            s_conn = GAP_CONNHANDLE_INIT;
            s_reset_tick = now;
            s_reset_step = 2u;
            return;
        }
        if ((now - s_reset_tick) >= SYS_TICKS(400u)) {
            (void)GAPBondMgr_SetParameter(GAPBOND_ERASE_ALLBONDS, 0, NULL);
            (void)EEPROM_ERASE(0x1000u, 4096u);
            Delay_Ms(50);
            SYS_ResetExecute();
        }
        return;
    }


    /* Re-read the bond count periodically.  The NV load may finish after
     * GAPROLE_STARTED, and a saved bond is the authoritative claimed state;
     * this also recovers if the boot-time read raced the bond manager. */
    now = SYS_GetSysTickCnt();
    if ((s_link_up == 0u) &&
        ((s_bond_poll_tick == 0u) || ((now - s_bond_poll_tick) >= SYS_TICKS(1000u)))) {
        uint8_t live = PAIR_GetBondCount();
        s_bond_poll_tick = now;
        g_pair_dbg_live_bond = live;
        if ((live != 0u) && (s_pairing != 0u)) {
            s_bonded    = 1u;
            s_pairing   = 0u;
            s_adv_dirty = 1u;
            s_ui_req    = PAIR_UI_LEAVE;
        }
    }

    /* 0) Deferred BLE housekeeping: bond mode + advertisement marker refresh.
     *    Runs in the main loop, never inside a GAP/bond callback. */
    if (s_adv_dirty != 0u) {
        s_adv_dirty = 0u;
        BLE_SetBondingAllowed(s_pairing);
        BLE_UpdatePairingAdv();
    }

    /* 1) Pairing page / resume animation (LCD+ANIM are only safe here). */
    if (s_ui_req == PAIR_UI_ENTER) {
        s_ui_req = PAIR_UI_NONE;
        if (ANIM_IsReady()) {
            ANIM_Stop();
        }
        LCD_ShowPairing();
    } else if (s_ui_req == PAIR_UI_LEAVE) {
        s_ui_req = PAIR_UI_NONE;
        ANIM_InvalidateScreen();
        if (ANIM_IsReady() && (ANIM_LoadFile(FLASH_USER_START) == 0u)) {
            ANIM_Play();
        } else {
            LCD_ShowNoFiles();
        }
    }

    /* 2) Drop links that never become encrypted.
     *    PAIRING mode: give the APP 30 s to bond (Android createBond + SMP can
     *    take a few seconds on the first pair; 3 s was killing the link before
     *    Just Works completed).
     *    Claimed mode: 15 s is plenty for a stored-LTK re-encryption. */
    if ((s_pairing == 0u) && (s_link_up != 0u) && (s_link_auth == 0u)) {
        uint32_t authTimeout = PAIR_LINK_AUTH_TIMEOUT_MS;
        now = SYS_GetSysTickCnt();
        if ((now - s_link_tick) >= SYS_TICKS(authTimeout)) {
            g_pair_dbg_auth_kills++;
            (void)GAPRole_TerminateLink(s_conn);
            s_link_up = 0u;
            s_conn    = GAP_CONNHANDLE_INIT;
        }
    }
}
