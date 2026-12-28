package com.nexa.soundbox

import android.graphics.Rect
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import java.math.BigDecimal
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class PaymentAdapter(
    private val onReplayClick: (PaymentRecord) -> Unit,
    private val onLongClick: ((PaymentRecord) -> Unit)? = null
) : ListAdapter<PaymentAdapter.PaymentRowModel, PaymentAdapter.PaymentViewHolder>(RowDiffCallback) {

    companion object {
        private const val CLICK_DEBOUNCE_MS = 600L
    }

    data class PaymentRowModel(
        val record: PaymentRecord,
        val amountText: String,
        val metaText: String,
        val badgeText: String?,
        val rowContentDescription: String
    )

    private val indianLocale: Locale = Locale.Builder()
        .setLanguage("en")
        .setRegion("IN")
        .build()

    private var lastClickedRecordId: String? = null
    private var lastClickElapsedMs: Long = 0L

    fun submitRecords(
        records: List<PaymentRecord>,
        lang: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val isEnglish = lang == "en"
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStartMs = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, 1)
        val tomorrowStartMs = cal.timeInMillis

        val todayTimeFormat = SimpleDateFormat("hh:mm a", indianLocale)
        val otherDayFormat = SimpleDateFormat("dd MMM, hh:mm a", indianLocale)
        val wholeFormat = NumberFormat.getNumberInstance(indianLocale).apply {
            minimumFractionDigits = 0
            maximumFractionDigits = 0
        }
        val paiseFormat = NumberFormat.getNumberInstance(indianLocale).apply {
            minimumFractionDigits = 2
            maximumFractionDigits = 2
        }

        val verifiedLabel = if (isEnglish) "Verified" else "वेरिफाइड"

        val rows = records.map { record ->
            val hasPaise = record.amountPaise % 100L != 0L
            val amountDecimal = BigDecimal.valueOf(record.amountPaise, 2)
            val formattedAmount = "₹ " + if (hasPaise) {
                paiseFormat.format(amountDecimal)
            } else {
                wholeFormat.format(amountDecimal)
            }

            val isToday = record.timestamp in todayStartMs until tomorrowStartMs
            val timeText = if (isToday) {
                todayTimeFormat.format(Date(record.timestamp))
            } else {
                otherDayFormat.format(Date(record.timestamp))
            }

            val metaParts = ArrayList<String>(3)
            if (!record.sender.equals(record.appName, ignoreCase = true)) {
                metaParts.add(record.appName)
            }
            metaParts.add(timeText)
            if (!record.utr.isNullOrBlank()) {
                val shortUtr = if (record.utr.length > 8) {
                    "UTR …${record.utr.takeLast(6)}"
                } else {
                    "UTR ${record.utr}"
                }
                metaParts.add(shortUtr)
            }
            val metaText = metaParts.joinToString(" • ")

            val badgeText = if (record.verified) verifiedLabel else null
            val contentDesc = if (isEnglish) {
                buildString {
                    append(record.sender).append(", ").append(formattedAmount)
                    append(", ").append(metaText)
                    if (badgeText != null) append(", ").append(badgeText)
                    append(". Tap to replay alert")
                }
            } else {
                buildString {
                    append(record.sender).append(", ").append(formattedAmount)
                    append(", ").append(metaText)
                    if (badgeText != null) append(", ").append(badgeText)
                    append("। आवाज़ दोबारा सुनने के लिए टैप करें")
                }
            }

            PaymentRowModel(
                record = record,
                amountText = formattedAmount,
                metaText = metaText,
                badgeText = badgeText,
                rowContentDescription = contentDesc
            )
        }

        submitList(rows)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PaymentViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_payment, parent, false)
        return PaymentViewHolder(
            itemView = view,
            onReplay = ::handleReplayClick,
            onLongPress = { record -> onLongClick?.invoke(record) }
        )
    }

    override fun onBindViewHolder(holder: PaymentViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private fun handleReplayClick(record: PaymentRecord) {
        val now = SystemClock.elapsedRealtime()
        if (record.id == lastClickedRecordId && now - lastClickElapsedMs < CLICK_DEBOUNCE_MS) {
            return
        }
        lastClickedRecordId = record.id
        lastClickElapsedMs = now
        onReplayClick(record)
    }

    class PaymentViewHolder(
        itemView: View,
        private val onReplay: (PaymentRecord) -> Unit,
        private val onLongPress: (PaymentRecord) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val cardItem: MaterialCardView = itemView.findViewById(R.id.cardPaymentItem)
        private val tvSender: TextView = itemView.findViewById(R.id.tvPaymentSender)
        private val tvMeta: TextView = itemView.findViewById(R.id.tvPaymentMeta)
        private val tvStatusBadge: TextView = itemView.findViewById(R.id.tvPaymentStatusBadge)
        private val tvAmount: TextView = itemView.findViewById(R.id.tvPaymentAmount)
        private val btnReplay: ImageButton = itemView.findViewById(R.id.btnReplayPayment)
        private val gapSmPx: Int = itemView.resources.getDimensionPixelSize(R.dimen.nexa_gap_sm)

        private var boundRecord: PaymentRecord? = null

        init {
            val clickListener = View.OnClickListener {
                boundRecord?.let(onReplay)
            }
            cardItem.setOnClickListener(clickListener)
            btnReplay.setOnClickListener(clickListener)
            btnReplay.isFocusable = false
            btnReplay.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

            cardItem.setOnLongClickListener {
                val record = boundRecord ?: return@setOnLongClickListener false
                onLongPress(record)
                true
            }
        }

        fun bind(model: PaymentRowModel) {
            boundRecord = model.record
            tvSender.text = model.record.sender
            tvAmount.text = model.amountText
            tvMeta.text = model.metaText

            if (model.badgeText != null) {
                tvStatusBadge.visibility = View.VISIBLE
                tvStatusBadge.text = model.badgeText
                updateMetaEndMargin(0)
            } else {
                tvStatusBadge.visibility = View.GONE
                updateMetaEndMargin(gapSmPx)
            }

            cardItem.contentDescription = model.rowContentDescription
        }

        private fun updateMetaEndMargin(targetMarginPx: Int) {
            val lp = tvMeta.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            if (lp.marginEnd != targetMarginPx) {
                lp.marginEnd = targetMarginPx
                tvMeta.layoutParams = lp
            }
        }
    }

    private object RowDiffCallback : DiffUtil.ItemCallback<PaymentRowModel>() {
        override fun areItemsTheSame(oldItem: PaymentRowModel, newItem: PaymentRowModel): Boolean {
            return oldItem.record.id == newItem.record.id
        }

        override fun areContentsTheSame(oldItem: PaymentRowModel, newItem: PaymentRowModel): Boolean {
            return oldItem == newItem
        }
    }
}

class PaymentSpacingDecoration(private val spacePx: Int) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val position = parent.getChildAdapterPosition(view)
        outRect.top = if (position > 0) spacePx else 0
    }
}
