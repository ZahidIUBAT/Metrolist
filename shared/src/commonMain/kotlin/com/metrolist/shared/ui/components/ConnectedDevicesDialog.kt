package com.metrolist.shared.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.metrolist.shared.deviceconnect.DcSyncState
import com.metrolist.shared.deviceconnect.DeviceConnectManager

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectedDevicesDialog(
    onDismiss: () -> Unit,
    deviceState: DeviceConnectManager.State? = null,
    syncState: DcSyncState = DcSyncState(),
    onEnableDeviceConnect: (() -> Unit)? = null,
    onTransferTo: (String) -> Unit = {},
    permissionRequired: Boolean = false,
) {
    BasicAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = 480.dp),
    ) {
        Surface(
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(Modifier.heightIn(max = 640.dp)) {
                ConnectedDevicesContent(
                    onClose = onDismiss,
                    deviceState = deviceState,
                    syncState = syncState,
                    onEnableDeviceConnect = onEnableDeviceConnect,
                    onTransferTo = onTransferTo,
                    permissionRequired = permissionRequired,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
    }
}
