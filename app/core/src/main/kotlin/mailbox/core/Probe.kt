package mailbox.core

/** 엔진이 순서를 지키는 지점. 시험은 이 지점마다 앱을 죽여 본다. */
enum class Step {
    LINK_READY,
    VAULT_INTENT_SAVED, VAULT_WRITTEN, VAULT_COMMITTED, VAULT_RECONCILED,
    RECEIVE_OPENED, RECEIVE_DECRYPTED, RECEIVE_STORED, RECEIVE_SAVED, RECEIPT_SENT, MAIL_DELETED,
    SEND_STORED, SEND_ENCRYPTED, SEND_SESSION_SAVED, SEND_PUT, SEND_MARKED,
    BURN_SHOWN,
    PARCEL_SENT, PHOTO_RESERVED, PHOTO_KEPT, PHOTOS_WIPED,
    RECEIPT_APPLIED,
    SETTING_SAVED, SETTING_PUT,
    DELETE_MARKED, DELETE_WIPED, DELETE_DONE, CONTACT_REMOVED,
    INVITE_SAVED, HANDSHAKE_PUT, OFFER_ACCEPTED, HELLO_ACCEPTED, WELCOME_ACCEPTED,
    ROOM_SAVED, ROOM_NOTE_SAVED, ROOM_NOTE_PUT, ROOM_NOTE_APPLIED, ROOM_SYNC_PUT, ROOM_SYNC_MARKED, ROOM_SYNC_APPLIED, ROOM_TEXT_MARKED,
    ROOM_RECORD_SAVED, ROOM_MARKED, ROOM_CONNECTION_REMOVED, ROOM_REMOVED,
    ROOM_MOVED,
}

/** 시험용 관찰 지점. 앱에서는 [None]을 쓴다. */
interface Probe {
    fun at(step: Step)

    /** 곧 서버로 나갈 libsignal 암호문. 같은 메시지 키를 두 번 쓰는지 검사할 때 쓴다. */
    fun sending(ciphertext: ByteArray)

    object None : Probe {
        override fun at(step: Step) = Unit
        override fun sending(ciphertext: ByteArray) = Unit
    }
}
