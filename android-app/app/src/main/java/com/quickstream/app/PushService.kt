package com.quickstream.app

import android.os.Handler
import android.os.Looper
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Avisos de Firebase: despiertan QuickStream aunque esté cerrado para que suene la
 * llamada de un amigo (la manda el servidor, ver server/push.js).
 */
class PushService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        Handler(Looper.getMainLooper()).post {
            Friends.init(applicationContext)
            Friends.setPushToken(token)
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val d = message.data
        Handler(Looper.getMainLooper()).post {
            Friends.init(applicationContext)
            when (d["type"]) {
                "incoming-call" -> Friends.onIncoming(
                    IncomingCall(
                        callId = d["callId"].orEmpty(),
                        room = d["room"].orEmpty(),
                        code = d["code"].orEmpty(),
                        fromId = d["fromId"].orEmpty(),
                        fromName = d["fromName"].orEmpty(),
                        kind = d["kind"].orEmpty().ifEmpty { "live" },
                        priv = d["priv"] == "1",
                        fromGuest = d["guest"] == "1",
                    )
                )
                "friend-msg" -> Friends.onFriendMessage(org.json.JSONObject(d.toMap()))
                "friend-msg-long" -> Friends.onLongMessage(d["from"].orEmpty(), d["msgId"].orEmpty())
                "friend-key" -> Friends.onFriendKey(org.json.JSONObject(d.toMap()))
                "friend-react" -> Friends.onFriendReaction(org.json.JSONObject(d.toMap()))
                "friend-request", "friend-accept" ->
                    Friends.onFriendRequest(d["type"].orEmpty(), d["from"].orEmpty(), d["fromName"].orEmpty(),
                        d["at"]?.toLongOrNull() ?: 0L)
                "friend-remove" -> Friends.onFriendRemoved(org.json.JSONObject(d.toMap()))
                "expelled" -> Friends.onExpelled(
                    d["identity"].orEmpty(), d["direct"] == "1", d["who"].orEmpty(), d["at"]?.toLongOrNull() ?: 0L)
                "call-cancelled" -> {
                    val cur = Friends.incoming.value
                    if (cur != null && cur.callId == d["callId"]) Friends.dismissIncoming()
                }
            }
        }
    }
}
