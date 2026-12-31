package app.knotwork.android.presentation.ui.common

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Shows the system's question about the local network whenever [prompt] has one, and hands the
 * answer back.
 *
 * @param prompt The ViewModel's prompt.
 */
// The permission exists from Android 17 on; [LocalNetworkPrompt] has no question before it.
@SuppressLint("InlinedApi")
@Composable
fun LocalNetworkPermissionEffect(prompt: LocalNetworkPrompt) {
    val question by prompt.question.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        prompt.onAnswered()
    }
    LaunchedEffect(question) {
        if (question?.takeToShow() == true) launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }
}

/**
 * Opens the app's page in Android settings, where a permission refused before can be allowed.
 *
 * @receiver Any context; the page opens in a task of its own.
 */
fun Context.openAppSettings() {
    startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}
