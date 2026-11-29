#ifndef __PAIRING_H__
#define __PAIRING_H__

#include <stdint.h>

/*===========================================================================
 * BLE pairing model V2 (headphone-like claim)
 *
 *   - No bond in NV  => PAIRING mode: screen shows PAIRING, scan response
 *     carries a service-data marker so the APP lists the device in "found".
 *   - First successful SMP bond (Just Works) claims the phone: pairing mode
 *     ends, marker is cleared, animation resumes.
 *   - Claimed device: only an encrypted (bonded) link is accepted; an
 *     unencrypted link is terminated after PAIR_LINK_AUTH_TIMEOUT_MS.
 *   - Re-pair: 5 rapid button clicks, or BLE CMD 0x34 sub=0x01 (FORGET).
 *     Both erase all bonds and reset the chip; after reset bond_count == 0
 *     so the device boots directly into PAIRING mode again.
 *===========================================================================*/

/* Called from the GAP state callback when the role reports GAPROLE_STARTED
 * (bond manager is ready at that point, so GAPBOND_BOND_COUNT is valid). */
void    PAIR_OnBleReady(void);

/* Link lifecycle hooks (called from ble_gatt.c GAP state callback). */
void    PAIR_OnLinkEstablished(uint16_t connHandle);
void    PAIR_OnLinkDown(void);

/* SMP pairing state callback (gapBondCBs_t.pairStateCB). */
void    PAIR_OnPairState(uint16_t connHandle, uint8_t state, uint8_t status);

/* Encryption complete (GAP_AUTHENTICATION_COMPLETE_EVENT). */
void    PAIR_OnEncrypted(void);

/* Current state accessors. */
uint8_t PAIR_IsPairingMode(void);       /* 1 = PAIRING window (claimable) */
uint8_t PAIR_IsLinkAuthorized(void);    /* 1 = current link is encrypted */
uint8_t PAIR_GetBondCount(void);

/* Re-pair / forget: erase all bonds and reset the chip (never returns). */
void    PAIR_RequestRepair(void);
void    PAIR_ForgetAndReset(void);

/* Main-loop maintenance: pairing-screen transitions and auth timeout. */
void    PAIR_Maintain(void);

/* Bring-up debug counters (readable via WCH-Link/OpenOCD; harmless in release). */
extern volatile uint32_t g_pair_dbg_maintain;
extern volatile uint32_t g_pair_dbg_ready;
extern volatile uint32_t g_pair_dbg_adv;
extern volatile uint32_t g_pair_dbg_state;
extern volatile uint32_t g_pair_dbg_state_cnt;
extern volatile uint32_t g_pair_dbg_adv_state;
extern volatile uint32_t g_pair_dbg_pairstate_cnt;
extern volatile uint32_t g_pair_dbg_pairstate_last;
extern volatile uint32_t g_pair_dbg_auth_kills;
extern volatile uint32_t g_pair_dbg_bond_count;
extern volatile uint32_t g_pair_dbg_cfg_bonding;
extern volatile uint32_t g_pair_dbg_cfg_iocap;
extern volatile uint32_t g_pair_dbg_cfg_pairmode;
extern volatile uint32_t g_pair_dbg_cfg_mitm;
extern volatile uint32_t g_pair_dbg_live_bond;
extern volatile uint32_t g_pair_dbg_pairmode_applied;
extern volatile uint32_t g_pair_dbg_autofail_applied;

#endif /* __PAIRING_H__ */
