.global LLE_IRQLibHandler

.extern ble_controller_func
.extern bleTaskSign


.section	.highcode.ble_controller_scheduler,"ax",@progbits
.align 2
.func
ble_controller_scheduler:
	jal ble_controller_func
	ecall
	.endfunc


.section	.highcode.LLE_IRQLibHandler,"ax",@progbits
.align 2
.func
LLE_IRQLibHandler:

	la x5, bleTaskSign
	lb x6, 0(x5)
	sb zero,0(x5)
	beqz x6, 1f

	csrr a1, mepc
	sw a1, 0( sp )					/* Save updated exception return address. */

	la a1, ble_controller_scheduler
	csrw mepc, a1
	jal LLE_IRQSubHandler
	mret

1:
	sw x1, 30 * 4( sp )

	jal LLE_IRQSubHandler

	lw x1, 30 * 4( sp )

	ret
	.endfunc
