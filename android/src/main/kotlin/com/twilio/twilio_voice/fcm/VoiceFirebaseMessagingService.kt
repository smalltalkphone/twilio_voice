package com.twilio.twilio_voice.fcm

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.telecom.*
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.twilio.twilio_voice.call.TVParameters
import com.twilio.twilio_voice.receivers.TVBroadcastReceiver
import com.twilio.twilio_voice.service.TVConnectionService
import com.twilio.twilio_voice.service.TVIncomingCallNotification
import com.twilio.twilio_voice.service.TVMissedCallNotification
import com.twilio.twilio_voice.service.counterpartyNumber
import com.twilio.twilio_voice.storage.StorageImpl
import com.twilio.twilio_voice.types.TelecomManagerExtension.canReadPhoneNumbers
import com.twilio.voice.CallException
import com.twilio.voice.CallInvite
import com.twilio.voice.CancelledCallInvite
import com.twilio.voice.MessageListener
import com.twilio.voice.Voice
import com.twilio.twilio_voice.types.TelecomManagerExtension.canReadPhoneState
import com.twilio.twilio_voice.types.TelecomManagerExtension.hasCallCapableAccount

class VoiceFirebaseMessagingService : FirebaseMessagingService(), MessageListener {

    companion object {
        private const val TAG = "VoiceFirebaseMessagingService"

        /**
         * Action used with [EXTRA_TOKEN] to send the FCM token to the TwilioVoicePlugin
         */
        const val ACTION_NEW_TOKEN = "ACTION_NEW_TOKEN"

        /**
         * Extra used with [ACTION_NEW_TOKEN] to send the FCM token to the TwilioVoicePlugin
         */
        const val EXTRA_FCM_TOKEN = "token"

        /**
         * Extra used with [ACTION_NEW_TOKEN] to send the FCM token to the TwilioVoicePlugin
         */
        const val EXTRA_TOKEN = "token"
    }


    override fun onNewToken(token: String) {
        val intent = Intent(ACTION_NEW_TOKEN).also {
            it.putExtra(EXTRA_FCM_TOKEN, token)
        }
        // In-app only (smalltalk_app #2344): a plain sendBroadcast handed the
        // FCM token to any app on the phone listening for this action.
        LocalBroadcastManager.getInstance(applicationContext).sendBroadcast(intent)
    }

    /**
     * Called when message is received.
     *
     * @param remoteMessage Object representing the message received from Firebase Cloud Messaging.
     */
    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        Log.d(TAG, "Received onMessageReceived()")
        // Not the payload or sender: they carry numbers and caller names, and
        // logcat keeps them in release builds (smalltalk_app #2343).
        // If application is running in the foreground use local broadcast to handle message.
        // Otherwise use the background isolate to handle message.
        if (remoteMessage.data.isNotEmpty()) {
            val valid = Voice.handleMessage(this, remoteMessage.data, this)
            if (!valid) {
                Log.d(TAG, "onMessageReceived: The message was not a valid Twilio Voice SDK payload, continuing...")
            }
        }
    }

    //region MessageListener
    @RequiresPermission(allOf = [Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS])
    @SuppressLint("MissingPermission")
    override fun onCallInvite(callInvite: CallInvite) {
        Log.d(
            TAG,
            // CallSid only: From, To and the custom parameters (the caller's
            // name) are personal data (smalltalk_app #2343).
            "onCallInvite: CallSid: ${callInvite.callSid}"
        )
        // Get TelecomManager instance
        val tm = applicationContext.getSystemService(Context.TELECOM_SERVICE) as TelecomManager

        val shouldRejectOnNoPermissions: Boolean = StorageImpl(applicationContext).rejectOnNoPermissions
        var missingPermissions: Array<String> = emptyArray()

        // Check permission READ_PHONE_STATE
        if (!tm.canReadPhoneState(applicationContext)) {
            missingPermissions += "No `READ_PHONE_STATE` permission, cannot check if phone account is registered. Request this with `requestReadPhoneStatePermission()`"
        }

        // Check permission READ_PHONE_NUMBERS
        if (!tm.canReadPhoneNumbers(applicationContext)) {
            missingPermissions += "No `READ_PHONE_NUMBERS` permission, cannot communicate with ConnectionService if not granted. Request this with `requestReadPhoneNumbersPermission()`"
        }

        // NOTE(cybex-dev): Foreground services requiring privacy permission e.g. microphone or
        // camera are required to be started in the foreground. Since we're using the Telecom's
        // PhoneAccount, we don't directly require microphone access. Further, microphone access
        // is always denied if the app requiring microphone access via a Foreground service
        // is in the background (by design).
//        // Check permission RECORD_AUDIO
//        if (!applicationContext.hasMicrophoneAccess()) {
//            shouldRejectCall = true
//            requiredPermissions += "No `RECORD_AUDIO` permission, VoiceSDK requires this permission. Request this with `requestMicPermission()`"
//        }

        if(!tm.hasCallCapableAccount(applicationContext, TVConnectionService::class.java.name)) {
            missingPermissions += "No call capable phone account registered. Request this with `registerPhoneAccount()`"
        }

        // If we have missingPermissions, then we cannot proceed with answering the call.
        if (missingPermissions.isNotEmpty()) {
            missingPermissions.forEach { Log.e(TAG, it) }

            // If we're not rejecting on no permissions, and can't answer because we don't have the required permissions / phone account, we let it ring.
            // This details a use-case where multiple instances of a user is logged in, and can accept the call on another device.
            if(!shouldRejectOnNoPermissions) {
                return
            }
            
            Log.e(TAG, "onCallInvite: Rejecting incoming call\nSID: ${callInvite.callSid}")

            // send broadcast to TVBroadcastReceiver, we notify Flutter about incoming call
            Intent(applicationContext, TVBroadcastReceiver::class.java).apply {
                action = TVBroadcastReceiver.ACTION_INCOMING_CALL_IGNORED
                putExtra(TVBroadcastReceiver.EXTRA_INCOMING_CALL_IGNORED_REASON, missingPermissions)
                putExtra(TVBroadcastReceiver.EXTRA_CALL_HANDLE, callInvite.callSid)
                LocalBroadcastManager.getInstance(applicationContext).sendBroadcast(this)
            }

            // Reject incoming call
            Log.d(TAG, "onCallInvite: Rejecting incoming call")
            callInvite.reject(applicationContext)

            return
        }

        // send broadcast to TVConnectionService, we notify the TelecomManager about incoming call
        Intent(applicationContext, TVConnectionService::class.java).apply {
            action = TVConnectionService.ACTION_INCOMING_CALL
            putExtra(TVConnectionService.EXTRA_INCOMING_CALL_INVITE, callInvite)
            applicationContext.startService(this)
        }

        // send broadcast to TVBroadcastReceiver, we notify Flutter about incoming call
        Intent(applicationContext, TVBroadcastReceiver::class.java).apply {
            action = TVBroadcastReceiver.ACTION_INCOMING_CALL
            putExtra(TVBroadcastReceiver.EXTRA_CALL_INVITE, callInvite)
            putExtra(TVBroadcastReceiver.EXTRA_CALL_HANDLE, callInvite.callSid)
            LocalBroadcastManager.getInstance(applicationContext).sendBroadcast(this)
        }
    }

    /**
     * The caller gave up (or the invite timed out) before the call was
     * answered — the ordinary end of every unanswered call.
     *
     * This used to `startForegroundService(ACTION_CANCEL_CALL_INVITE)`, but
     * the service's cancel branch never called `startForeground()`, so
     * Android killed the whole process for the broken promise
     * (`ForegroundServiceDidNotStartInTimeException`) — on a missed call,
     * with the app in the foreground, taking the incoming-call notification's
     * owner down with it while the notification itself survived. Cancelling
     * an invite needs no service start at all: the connection lives in this
     * process (`TVConnectionService.activeConnections`), so tear it down
     * directly on the main thread, where Telecom callbacks belong.
     */
    override fun onCancelledCallInvite(cancelledCallInvite: CancelledCallInvite, callException: CallException?) {
        Log.d(TAG, "onCancelledCallInvite: ", callException)
        val callSid = cancelledCallInvite.callSid
        Handler(Looper.getMainLooper()).post {
            TVConnectionService.getConnection(callSid)?.onAbort() ?: run {
                Log.w(TAG, "onCancelledCallInvite: no connection for $callSid")
                // The orphan miss (smalltalk_app #516): the process died
                // between invite and cancel, so no Connection exists and
                // onAbort — where the missed-call notice is normally posted —
                // never runs. The phone still rang (the ringing notification
                // survives process death), so the miss is real and must leave
                // its trace. The cancelled invite carries the same custom
                // parameters the ring resolved its name from.
                val number = counterpartyNumber(cancelledCallInvite.from)
                TVMissedCallNotification.show(
                    applicationContext,
                    cancelledCallInvite.customParameters[TVParameters.PARAM_CALLER_NAME]
                        ?: number?.let { if (it.length == 7) "${it.take(3)}-${it.drop(3)}" else it }
                        ?: "Unknown caller",
                    number,
                )
            }
            // Orphan backstop: if the process was restarted between invite and
            // cancel, no Connection exists to dismiss the ring — but the
            // notification survives process death and must not outlive its
            // call. Only skip when a DIFFERENT invite is still legitimately
            // ringing (the shared NOTIFICATION_ID belongs to it, not us).
            val otherStillRinging = TVConnectionService.getIncomingCallHandle()
                ?.let { it != callSid } ?: false
            if (!otherStillRinging) {
                TVIncomingCallNotification.dismiss(applicationContext)
            }
        }
    }
    //endregion
}