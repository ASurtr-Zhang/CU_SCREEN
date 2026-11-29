package com.asurtr.cuso4__v1.ui.fragment

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.LinearLayoutManager
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.databinding.FragmentDiscoveredDevicesBinding
import com.asurtr.cuso4__v1.ui.adapter.DeviceAdapter
import com.asurtr.cuso4__v1.ui.device.DeviceNotices
import com.asurtr.cuso4__v1.ui.device.UserNotice
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.viewmodel.DeviceViewModel

/**
 * 「已发现」栏（B1，需求 §2.2 / 配对模型 V2 §3.1）：复用既有扫描与四重校验展示。
 *
 * 流程：点击「连接」→ **确认框** → 经仲裁器 `requestUserConnect` → 连接成功由
 * `DeviceViewModel` 写入「已配对」记录 → 既有联网校验（SN/归属/保修）照旧自动执行。
 *
 * **只显示处于配对模式的设备**：判据 = 广播 Service Data 标记（`ble/PairingAdv.kt`，
 * 由 `DeviceViewModel.isPairingModeDevice` 提供）；无标记的旧固件设备不出现，
 * 列表空态文案是 `discovered_empty_hint`（"附近没有处于配对模式的设备"）。
 */
class DiscoveredDevicesFragment : Fragment() {

    private var _binding: FragmentDiscoveredDevicesBinding? = null
    private val binding get() = _binding!!

    private val viewModel: DeviceViewModel by activityViewModels()

    private lateinit var adapter: DeviceAdapter

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.values.all { it }) {
            if (_binding != null) startScanning()
        } else {
            context?.let {
                Toast.makeText(it, getString(R.string.need_permissions), Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDiscoveredDevicesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = DeviceAdapter(
            onConnectClick = { device -> confirmConnect(device) },
            connectedMac = { viewModel.connectedMac.value },
            verifyResult = { viewModel.verifyResult.value },
            developerMode = { DeveloperMode.isEnabled() }
        )
        binding.rvDevices.layoutManager = LinearLayoutManager(requireContext())
        binding.rvDevices.adapter = adapter

        binding.btnScan.setOnClickListener {
            if (!viewModel.hasBluetoothPermissions) {
                requestPermissions()
                return@setOnClickListener
            }
            startScanning()
        }
        binding.btnStopScan.setOnClickListener { stopScanning() }

        setupObservers()

        // 首次进入：需要权限就先申请，已有权限直接扫描（沿用旧设备页行为）
        if (viewModel.hasBluetoothPermissions) {
            startScanning()
        } else {
            requestPermissions()
        }
    }

    private fun setupObservers() {
        viewModel.scannedDevices.observe(viewLifecycleOwner) { devices ->
            // 只列配对模式设备：标记解析在 BLEClient/PairingAdv，判据在 ViewModel
            val visible = devices.filter { viewModel.isPairingModeDevice(it) }
            adapter.submitList(visible)
            binding.tvDeviceCount.text = getString(R.string.scanned_count, visible.size)
            binding.tvEmptyDevices.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        }

        // 已连接设备换人 → 列表要重绑（同一 MAC 的项要从"可连接"变成"已连接"）
        viewModel.connectedMac.observe(viewLifecycleOwner) { adapter.notifyDataSetChanged() }
        // 四重校验结论变化 → 已连接那一行的实测值/状态要刷新
        viewModel.verifyResult.observe(viewLifecycleOwner) { adapter.notifyDataSetChanged() }
        // B2b：开发者模式切换 ⇒ SN/dBm/容量/校验列出现或消失
        DeveloperMode.enabled.observe(viewLifecycleOwner) { adapter.notifyDataSetChanged() }
    }

    /**
     * 点击连接 → 确认（"以下设备处于配对模式，点击即可连接并添加"）。
     *
     * 确认后**只经仲裁器**：传输中/远控占用会被拒，按 `UI_COPY` 弹对应文案。
     */
    private fun confirmConnect(device: BLEClient.DeviceInfo) {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.action_connect)
            .setMessage(R.string.discovered_pairing_hint)
            .setPositiveButton(R.string.common_confirm) { _, _ ->
                val result = viewModel.requestConnect(device.device.address)
                if (!result.accepted) showNotice(DeviceNotices.forReject(result.rejectReason()))
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    private fun showNotice(notice: UserNotice) {
        val builder = AlertDialog.Builder(requireContext())
            .setMessage(notice.messageRes)
            .setPositiveButton(R.string.common_confirm, null)
        notice.titleRes?.let { builder.setTitle(it) }
        builder.show()
    }

    private fun startScanning() {
        binding.btnScan.text = getString(R.string.scanning)
        binding.btnScan.isEnabled = false
        // [D3] 「停止扫描」只在扫描期间显示；之前一直可见，停止后点它也没有反馈
        binding.btnStopScan.isVisible = true
        viewModel.startScan()
    }

    private fun stopScanning() {
        binding.btnScan.text = getString(R.string.scan_device)
        binding.btnScan.isEnabled = true
        binding.btnStopScan.isVisible = false
        viewModel.stopScan()
    }

    private fun requestPermissions() {
        val permissions = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.BLUETOOTH_SCAN)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (permissions.isNotEmpty()) {
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
