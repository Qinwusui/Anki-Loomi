package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** 兼容服务端布尔 true/false 与本地/旧缓存整数 1/0 的反序列化器。 */
object FlexIntSerializer : KSerializer<Int> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("FlexInt", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)
    override fun deserialize(decoder: Decoder): Int {
        if (decoder is JsonDecoder) {
            val elem = decoder.decodeJsonElement()
            if (elem is JsonPrimitive) {
                elem.booleanOrNull?.let { return if (it) 1 else 0 }
                elem.intOrNull?.let { return it }
                val raw = elem.content.trim().lowercase()
                return when (raw) {
                    "true" -> 1
                    "false", "" -> 0
                    else -> raw.toIntOrNull() ?: 0
                }
            }
        }
        return decoder.decodeInt()
    }
}

/** User 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class User(
    val id: String = "",
    val email: String = "",
    val role: String = "",
    val nickname: String = "",
    @SerialName("avatar_url") val avatarUrl: String = "",
    /** male 或 female。旧会话缺少此字段时，需在线核对资料。 */
    val gender: String = "",
)

/** ProfileInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class ProfileInput(
    val nickname: String = "",
    @SerialName("avatar_url") val avatarUrl: String = "",
)

/** Session 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Session(
    val user: User,
    @SerialName("session_id") val sessionId: String,
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("expires_at") val expiresAt: Long,
) {
    override fun toString(): String = "Session(***)"
}

/** Credentials 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Credentials(
    val email: String = "",
    val password: String = "",
    val code: String = "",
    val purpose: String = "",
    val nickname: String = "",
    @SerialName("device_id") val deviceId: String = "",
    @SerialName("device_name") val deviceName: String = "",
    @SerialName("device_os") val deviceOs: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    /** 仅注册时发送，其他请求沿用默认空值，序列化时省略。 */
    val gender: String = "",
)

/** Accepted 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Accepted(
    val ok: Boolean = false,
    @SerialName("user_id") val userId: String = "",
    val id: String = "",
    val seq: Long = 0L,
)

/** Device 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Device(
    val id: String = "",
    @SerialName("user_id") val userId: String = "",
    val email: String = "",
    @SerialName("device_id") val deviceId: String = "",
    @SerialName("device_name") val deviceName: String = "",
    @SerialName("device_os") val deviceOs: String = "",
    @SerialName("last_ip") val lastIp: String = "",
    @SerialName("expires_at") val expiresAt: Long = 0L,
)

/** Couple 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Couple(
    val id: String = "",
    @SerialName("user_a_id") val userAId: String = "",
    @SerialName("user_b_id") val userBId: String = "",
    val status: String = "",
    @SerialName("invite_code") val inviteCode: String = "",
    @SerialName("love_start_date") val loveStartDate: String = "",
    @SerialName("next_meeting_date") val nextMeetingDate: String = "",
    @SerialName("next_meeting_note") val nextMeetingNote: String = "",
    @SerialName("space_cover_media_id") val spaceCoverMediaId: String = "",
    @SerialName("space_bio") val spaceBio: String = "",
    @SerialName("partner_id") val partnerId: String = "",
    @SerialName("partner_nickname") val partnerNickname: String = "",
    @SerialName("partner_avatar_url") val partnerAvatarUrl: String = "",
    @SerialName("partner_online") val partnerOnline: Boolean = false,
    @SerialName("cooling_until") val coolingUntil: Long = 0L,
    @SerialName("created_at") val createdAt: Long = 0L,
    @SerialName("memoir_available") val memoirAvailable: Boolean = false,
)

/** SpaceMetaInput 的不可变协议快照。 */
@Immutable @Serializable
data class SpaceMetaInput(
    @SerialName("space_cover_media_id") val spaceCoverMediaId: String = "",
    @SerialName("space_bio") val spaceBio: String = "",
)

/** CoupleMetaInput 的不可变协议快照。 */
@Immutable @Serializable
data class CoupleMetaInput(
    @SerialName("love_start_date") val loveStartDate: String = "",
    @SerialName("next_meeting_date") val nextMeetingDate: String = "",
    @SerialName("next_meeting_note") val nextMeetingNote: String = "",
)

/** PairInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class PairInput(
    @SerialName("invite_code") val inviteCode: String = "",
    @SerialName("love_start_date") val loveStartDate: String = "",
)

/** Outgoing 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Outgoing(
    @SerialName("client_msg_id") val clientMsgId: String,
    @SerialName("msg_type") val msgType: String,
    @SerialName("content_md") val contentMd: String = "",
    @SerialName("media_id") val mediaId: String = "",
    @SerialName("quote_msg_id") val quoteMsgId: String = "",
    @SerialName("quote_question_id") val quoteQuestionId: String = "",
    @SerialName("quote_question_title") val quoteQuestionTitle: String = "",
    @SerialName("quote_question_answers_json") val quoteQuestionAnswersJson: String = "",
    @SerialName("quote_post_id") val quotePostId: String = "",
    @SerialName("quote_post_author_id") val quotePostAuthorId: String = "",
    @SerialName("quote_post_title") val quotePostTitle: String = "",
    @SerialName("quote_post_excerpt") val quotePostExcerpt: String = "",
    @SerialName("quote_post_media_id") val quotePostMediaId: String = "",
    @SerialName("quote_tx_id") val quoteTxId: String = "",
    @SerialName("quote_tx_type") val quoteTxType: String = "",
    @SerialName("quote_tx_category") val quoteTxCategory: String = "",
    @SerialName("quote_tx_amount_cents") val quoteTxAmountCents: Long = 0L,
    @SerialName("quote_tx_currency") val quoteTxCurrency: String = "",
    @SerialName("quote_tx_account_name") val quoteTxAccountName: String = "",
    @SerialName("quote_tx_to_account_name") val quoteTxToAccountName: String = "",
    @SerialName("quote_tx_operator_id") val quoteTxOperatorId: String = "",
    @SerialName("quote_tx_note") val quoteTxNote: String = "",
    @SerialName("quote_tx_occurred_at") val quoteTxOccurredAt: Long = 0L,
    @SerialName("quote_tx_receipt_media_id") val quoteTxReceiptMediaId: String = "",
)

/** Message 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Message(
    val id: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    @SerialName("sender_id") val senderId: String = "",
    @SerialName("client_msg_id") val clientMsgId: String = "",
    val seq: Long = 0L,
    @SerialName("msg_type") val msgType: String = "",
    @SerialName("content_md") val contentMd: String = "",
    @SerialName("media_id") val mediaId: String? = null,
    @SerialName("quote_msg_id") val quoteMsgId: String? = null,
    @SerialName("quote_question_id") val quoteQuestionId: String? = null,
    @SerialName("quote_question_title") val quoteQuestionTitle: String? = null,
    @SerialName("quote_question_answers_json") val quoteQuestionAnswersJson: String? = null,
    @SerialName("quote_post_id") val quotePostId: String? = null,
    @SerialName("quote_post_author_id") val quotePostAuthorId: String? = null,
    @SerialName("quote_post_title") val quotePostTitle: String? = null,
    @SerialName("quote_post_excerpt") val quotePostExcerpt: String? = null,
    @SerialName("quote_post_media_id") val quotePostMediaId: String? = null,
    @SerialName("quote_tx_id") val quoteTxId: String? = null,
    @SerialName("quote_tx_type") val quoteTxType: String? = null,
    @SerialName("quote_tx_category") val quoteTxCategory: String? = null,
    @SerialName("quote_tx_amount_cents") val quoteTxAmountCents: Long? = null,
    @SerialName("quote_tx_currency") val quoteTxCurrency: String? = null,
    @SerialName("quote_tx_account_name") val quoteTxAccountName: String? = null,
    @SerialName("quote_tx_to_account_name") val quoteTxToAccountName: String? = null,
    @SerialName("quote_tx_operator_id") val quoteTxOperatorId: String? = null,
    @SerialName("quote_tx_note") val quoteTxNote: String? = null,
    @SerialName("quote_tx_occurred_at") val quoteTxOccurredAt: Long? = null,
    @SerialName("quote_tx_receipt_media_id") val quoteTxReceiptMediaId: String? = null,
    @SerialName("recalled_at") val recalledAt: Long? = null,
    /** 仅保存消息类型标记，真实字段另经在线权限校验取回。 */
    @SerialName("cycle_card") @Serializable(with = FlexIntSerializer::class) val cycleCard: Int = 0,
    /** 完成上传并确认消息后才会出现的附件列表。 */
    @SerialName("attachments_json") val attachmentsJson: String? = null,
    @SerialName("read_at") val readAt: Long? = null,
    @SerialName("created_at") val createdAt: Long = 0L,
    @SerialName("bot_card") val botCard: String? = null,
    /** 仅同步回看排除位，不传机器人内部键或已经解除的引用。旧载荷仍检查已有字段。 */
    @SerialName("day_excluded") @Serializable(with = FlexIntSerializer::class) val dayExcluded: Int = 0,
)

/** 每日一问答案快照，作者 ID 用于按当前查看者区分「我」与「TA」。 */
@Immutable @Serializable
data class QuotedAnswer(
    @SerialName("author_id") val authorId: String = "",
    val content: String = "",
)

/** 每日一问引用：服务端在发送时校验双方已作答并冻结问题与答案。 */
@Immutable @Serializable
data class QuotedQuestion(
    val id: String = "",
    val title: String = "",
    val answers: List<QuotedAnswer> = emptyList(),
)

/** 甜蜜广场说说引用快照；作者与首图 ID 由服务端冻结。 */
@Immutable @Serializable
data class QuotedPost(
    val id: String = "",
    val authorId: String = "",
    val title: String = "",
    val excerpt: String = "",
    val mediaId: String = "",
)

/** 账本流水引用快照；金额采用整数分，occurredAt 为本地展示时区换算的 Unix 秒。 */
@Immutable @Serializable
data class QuotedTransaction(
    val id: String = "",
    val txType: String = "",
    val category: String = "",
    val amountCents: Long = 0L,
    val currency: String = "",
    val accountName: String = "",
    val toAccountName: String = "",
    val operatorId: String = "",
    val note: String = "",
    val occurredAt: Long = 0L,
    val receiptMediaId: String = "",
)

/** ReadReceipt 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class ReadReceipt(
    val seq: Long = 0L,
)

/** Media 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Media(
    val id: String = "",
    @SerialName("size_bytes") val sizeBytes: Long = 0L,
    @SerialName("mime_type") val mimeType: String = "",
)

/** Signed 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Signed(
    val url: String = "",
    @SerialName("expires_at") val expiresAt: Long = 0L,
)

/** PostInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class PostInput(
    val title: String = "",
    @SerialName("content_md") val contentMd: String = "",
    @SerialName("media_ids") val mediaIds: List<String> = emptyList(),
    @SerialName("media_ids_json") val mediaIdsJson: String = "",
    @SerialName("location_name") val locationName: String = "",
    val mood: String = "",
    val weather: String = "",
    val pinned: Boolean? = null,
)

/** Post 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Post(
    val id: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    @SerialName("author_id") val authorId: String = "",
    val title: String = "",
    @SerialName("content_md") val contentMd: String = "",
    @SerialName("media_ids_json") val mediaIdsJson: String = "",
    @SerialName("location_name") val locationName: String = "",
    val mood: String = "",
    val weather: String = "",
    @Serializable(with = FlexIntSerializer::class) val pinned: Int = 0,
    @SerialName("updated_at") val updatedAt: Long = 0L,
    @SerialName("created_at") val createdAt: Long = 0L,
)

/** 广场自定义相册与照片。 */
@Immutable @Serializable
data class PlazaAlbum(
    val id: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    val name: String = "",
    val description: String = "",
    @SerialName("cover_media_id") val coverMediaId: String = "",
    @SerialName("photo_count") val photoCount: Int = 0,
    @SerialName("created_by") val createdBy: String = "",
    @SerialName("created_at") val createdAt: Long = 0L,
)

@Immutable @Serializable
data class PlazaAlbumInput(
    val name: String = "",
    val description: String = "",
    @SerialName("cover_media_id") val coverMediaId: String = "",
)

@Immutable @Serializable
data class PlazaAlbumPhoto(
    val id: String = "",
    @SerialName("album_id") val albumId: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    @SerialName("media_id") val mediaId: String = "",
    val caption: String = "",
    @SerialName("uploader_id") val uploaderId: String = "",
    @SerialName("created_at") val createdAt: Long = 0L,
)

@Immutable @Serializable
data class PlazaAlbumPhotoInput(
    @SerialName("media_id") val mediaId: String = "",
    val caption: String = "",
)

/** 广场留言板。 */
@Immutable @Serializable
data class GuestbookEntry(
    val id: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    @SerialName("author_id") val authorId: String = "",
    val content: String = "",
    @SerialName("reply_content") val replyContent: String = "",
    @SerialName("reply_author_id") val replyAuthorId: String = "",
    @SerialName("replied_at") val repliedAt: Long = 0L,
    @SerialName("created_at") val createdAt: Long = 0L,
)

@Immutable @Serializable
data class GuestbookInput(val content: String = "")

@Immutable @Serializable
data class GuestbookReplyInput(@SerialName("reply_content") val replyContent: String = "")

/** ReactionInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class ReactionInput(
    @SerialName("parent_id") val parentId: String = "",
    @SerialName("reaction_type") val reactionType: String = "",
    val emoji: String = "",
    val content: String = "",
)

/** Reaction 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Reaction(
    val id: String = "",
    @SerialName("post_id") val postId: String = "",
    @SerialName("parent_id") val parentId: String? = null,
    @SerialName("author_id") val authorId: String = "",
    @SerialName("reaction_type") val reactionType: String = "",
    val emoji: String = "",
    val content: String = "",
    @SerialName("created_at") val createdAt: Long = 0L,
    val depth: Int = 0,
    val deleted: Boolean = false,
)

/** PresenceInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class PresenceInput(
    val latitude: Double? = null,
    val longitude: Double? = null,
    @SerialName("location_accuracy") val locationAccuracy: Double = 0.0,
    val city: String = "",
    @SerialName("fuzzy_distance_only") val fuzzyDistanceOnly: Boolean = false,
    @SerialName("battery_pct") val batteryPct: Int = 0,
    @SerialName("is_charging") val isCharging: Boolean = false,
    @SerialName("dnd_enabled") val dndEnabled: Boolean = false,
    @SerialName("weather_summary") val weatherSummary: String = "",
    @SerialName("temp_c") val tempC: Double = 0.0,
    @SerialName("geofence_label") val geofenceLabel: String = "",
    @SerialName("goodnight_at") val goodnightAt: Long = 0L,
)

/** Presence 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Presence(
    @SerialName("location_mode") val locationMode: String = "off",
    @SerialName("location_revision") val locationRevision: Long = 0,
    @SerialName("sampled_at") val sampledAt: Long = 0,
    @SerialName("user_id") val userId: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    val latitude: Double? = null,
    val longitude: Double? = null,
    @SerialName("location_accuracy") val locationAccuracy: Double = 0.0,
    val city: String = "",
    @SerialName("fuzzy_distance_only") @Serializable(with = FlexIntSerializer::class) val fuzzyDistanceOnly: Int = 0,
    @SerialName("battery_pct") val batteryPct: Int = 0,
    @SerialName("is_charging") @Serializable(with = FlexIntSerializer::class) val isCharging: Int = 0,
    @SerialName("dnd_enabled") @Serializable(with = FlexIntSerializer::class) val dndEnabled: Int = 0,
    @SerialName("weather_summary") val weatherSummary: String = "",
    @SerialName("temp_c") val tempC: Double = 0.0,
    @SerialName("geofence_label") val geofenceLabel: String = "",
    @SerialName("goodnight_at") val goodnightAt: Long = 0L,
    @SerialName("updated_at") val updatedAt: Long = 0L,
)

/** EntryInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class EntryInput(
    val title: String = "",
    @SerialName("ends_at") val endsAt: Long = 0L,
    @SerialName("calendar_type") val calendarType: String = "",
    @SerialName("date_str") val dateStr: String = "",
    @SerialName("lunar_month") val lunarMonth: Int = 0,
    @SerialName("lunar_day") val lunarDay: Int = 0,
    @SerialName("remind_days") val remindDays: List<Int> = emptyList(),
    val content: String = "",
    @SerialName("unlock_at") val unlockAt: Long = 0L,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val url: String = "",
    @SerialName("question_id") val questionId: String = "",
    val done: Boolean = false,
)

/** Entry 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Entry(
    val id: String = "",
    @SerialName("user_id") val userId: String = "",
    @SerialName("author_id") val authorId: String? = null,
    val title: String = "",
    @SerialName("ends_at") val endsAt: Long = 0L,
    @Serializable(with = FlexIntSerializer::class) val active: Int = 0,
    @SerialName("calendar_type") val calendarType: String = "",
    @SerialName("date_str") val dateStr: String = "",
    @SerialName("lunar_month") val lunarMonth: Int = 0,
    @SerialName("lunar_day") val lunarDay: Int = 0,
    @SerialName("remind_days_json") val remindDaysJson: String = "",
    val content: String? = null,
    @SerialName("unlock_at") val unlockAt: Long = 0L,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val url: String = "",
    @SerialName("answer_id") val answerId: String? = null,
    @Serializable(with = FlexIntSerializer::class) val done: Int = 0,
    val locked: Boolean = false,
    @SerialName("created_at") val createdAt: Long = 0L,
)

/** WishUpdate & AccountUpdate 的不可变协议快照。 */
@Immutable @Serializable
data class WishUpdate(val done: Boolean)

@Immutable @Serializable
data class AccountUpdate(val name: String)

/** AccountInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class AccountInput(
    val name: String = "",
    @SerialName("pool_type") val poolType: String = "",
    @SerialName("owner_user_id") val ownerUserId: String = "",
    val currency: String = "",
    @SerialName("balance_cents") val balanceCents: Long = 0L,
)

/** Account 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Account(
    val id: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    @SerialName("owner_user_id") val ownerUserId: String? = null,
    @SerialName("pool_type") val poolType: String = "",
    val name: String = "",
    @SerialName("balance_cents") val balanceCents: Long = 0L,
    val currency: String = "",
    @SerialName("updated_at") val updatedAt: Long = 0L,
    @SerialName("created_by") val createdBy: String = "",
)

/** TransactionInput 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class TransactionInput(
    @SerialName("account_id") val accountId: String = "",
    @SerialName("to_account_id") val toAccountId: String = "",
    @SerialName("tx_type") val txType: String = "",
    @SerialName("amount_cents") val amountCents: Long = 0L,
    val category: String = "",
    val note: String = "",
    @SerialName("receipt_media_id") val receiptMediaId: String = "",
    @SerialName("occurred_at") val occurredAt: Long = 0L,
)

/** Transaction 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Transaction(
    val id: String = "",
    @SerialName("couple_id") val coupleId: String = "",
    @SerialName("account_id") val accountId: String = "",
    @SerialName("to_account_id") val toAccountId: String? = null,
    @SerialName("pool_type") val poolType: String = "",
    @SerialName("operator_id") val operatorId: String = "",
    @SerialName("tx_type") val txType: String = "",
    @SerialName("amount_cents") val amountCents: Long = 0L,
    val category: String = "",
    val note: String = "",
    @SerialName("receipt_media_id") val receiptMediaId: String? = null,
    @SerialName("occurred_at") val occurredAt: Long = 0L,
    @SerialName("created_at") val createdAt: Long = 0L,
)

/** Weather 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Weather(
    @SerialName("temp_c") val tempC: Double = 0.0,
    @SerialName("weather_summary") val weatherSummary: String = "",
)

/** 服务端当前启用的天气与城市反查来源，用于设置页署名。 */
@Immutable @Serializable
data class Sources(
    @SerialName("city_source") val citySource: String = "",
    @SerialName("weather_source") val weatherSource: String = "",
)

/** IceServer 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class IceServer(
    val urls: List<String> = emptyList(),
    val username: String = "",
    val credential: String = "",
)

/** IceConfig 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class IceConfig(
    @SerialName("ice_servers") val iceServers: List<IceServer> = emptyList(),
)

/** Health 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Health(
    val status: String = "",
    @SerialName("heap_bytes") val heapBytes: Long = 0L,
    @SerialName("online_devices") val onlineDevices: Int = 0,
    val database: String = "",
    val domain: String = "",
)

/** AdminSettings 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class AdminSettings(
    @SerialName("smtp_host") val smtpHost: String = "",
    @SerialName("smtp_port") val smtpPort: Int = 0,
    @SerialName("smtp_user") val smtpUser: String = "",
    @SerialName("smtp_password") val smtpPassword: String = "",
    @SerialName("smtp_from") val smtpFrom: String = "",
    @SerialName("turn_host") val turnHost: String = "",
    @SerialName("turn_port") val turnPort: Int = 0,
    @SerialName("turn_tls_port") val turnTlsPort: Int = 0,
    @SerialName("turn_shared_secret") val turnSharedSecret: String = "",
    @SerialName("weather_provider") val weatherProvider: String = "",
    @SerialName("weather_host") val weatherHost: String = "",
    @SerialName("weather_key") val weatherKey: String = "",
    @SerialName("map_provider") val mapProvider: String = "",
    @SerialName("map_key") val mapKey: String = "",
)

/** Watch 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Watch(
    val url: String = "",
    val position: Long = 0L,
    val playing: Boolean = false,
)

/** MessageReaction 与输入快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class MessageReaction(
    val id: String = "",
    @SerialName("message_id") val messageId: String = "",
    @SerialName("user_id") val userId: String = "",
    val emoji: String = "",
    @SerialName("created_at") val createdAt: Long = 0L,
    val deleted: Boolean = false,
)

@Immutable @Serializable
data class MessageReactionInput(val emoji: String = "")

/** Typing 的不可变协议快照。 */
@Immutable @Serializable
data class Typing(val active: Boolean = true)

/** Signal 的不可变协议快照，时间戳采用 Unix 秒。 */
@Immutable @Serializable
data class Signal(
    @SerialName("call_id") val callId: String = "",
    val kind: String = "",
    val video: Boolean = false,
    val sdp: String = "",
    val candidate: String = "",
    val mid: String = "",
    val index: Int = 0,
    val mode: String = "voice",
)
