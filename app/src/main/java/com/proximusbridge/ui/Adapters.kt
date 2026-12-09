package com.proximusbridge.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.proximusbridge.data.BridgeFileItem
import com.proximusbridge.data.BridgeMessage
import com.proximusbridge.data.FormatUtils
import com.proximusbridge.data.PeerDevice
import com.proximusbridge.databinding.ItemFileBinding
import com.proximusbridge.databinding.ItemMessageBinding
import com.proximusbridge.databinding.ItemPeerBinding

class PeerAdapter(
    private val onSelect: (PeerDevice) -> Unit,
    private val onBrowseRemote: (PeerDevice) -> Unit
) : RecyclerView.Adapter<PeerAdapter.VH>() {

    private var items: List<PeerDevice> = emptyList()
    private var selectedId: String? = null

    fun submit(list: List<PeerDevice>, selectedPeerId: String?) {
        items = list
        selectedId = selectedPeerId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemPeerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        b.tvPeerIcon.text = item.platformIcon()
        b.tvPeerName.text = item.name
        val tag = if (item.isManual) " • Вручную" else ""
        b.tvPeerAddress.text = "${item.platformLabel()} • ${item.ip}:${item.port}$tag"
        b.tvPeerPinTag.visibility = if (item.pinRequired) View.VISIBLE else View.GONE
        b.layoutPeerSelect.isSelected = (item.id == selectedId)
        b.layoutPeerSelect.setOnClickListener { onSelect(item) }
        b.btnPeerBrowse.setOnClickListener { onBrowseRemote(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemPeerBinding) : RecyclerView.ViewHolder(binding.root)
}

class FileAdapter(
    private val onOpenOrInstall: (BridgeFileItem) -> Unit,
    private val onRemove: (BridgeFileItem) -> Unit
) : RecyclerView.Adapter<FileAdapter.VH>() {

    private var items: List<BridgeFileItem> = emptyList()

    fun submit(list: List<BridgeFileItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        b.tvFileName.text = item.name
        b.tvFileBadge.text = if (item.isShared) "Общий" else if (item.isApk()) "APK" else "Получен"
        val dirLabel = if (item.isShared) "доступен в сети" else "от ${item.sender}"
        b.tvFileMeta.text = "${FormatUtils.formatSize(item.size)} • $dirLabel • ${FormatUtils.formatTime(item.timestampMs)}"
        b.btnFilePrimary.text = if (item.isApk() && !item.isShared) "Установить APK" else "Открыть"
        b.btnFilePrimary.setOnClickListener { onOpenOrInstall(item) }
        b.btnFileRemove.setOnClickListener { onRemove(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemFileBinding) : RecyclerView.ViewHolder(binding.root)
}

class MessageAdapter(
    private val onCopy: (BridgeMessage) -> Unit,
    private val onOpenUrl: (String) -> Unit,
    private val onDelete: (BridgeMessage) -> Unit
) : RecyclerView.Adapter<MessageAdapter.VH>() {

    private var items: List<BridgeMessage> = emptyList()

    fun submit(list: List<BridgeMessage>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        val dir = if (item.isOutgoing) "Отправлено (${item.sender})" else "от ${item.sender}"
        b.tvMsgMeta.text = "$dir • ${FormatUtils.formatTime(item.timestampMs)}"
        b.tvMsgBody.text = item.text

        val url = FormatUtils.extractFirstUrl(item.text)
        if (url != null) {
            b.btnMsgOpenUrl.visibility = View.VISIBLE
            b.btnMsgOpenUrl.setOnClickListener { onOpenUrl(url) }
        } else {
            b.btnMsgOpenUrl.visibility = View.GONE
        }
        b.btnMsgCopy.setOnClickListener { onCopy(item) }
        b.btnMsgDelete.setOnClickListener { onDelete(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemMessageBinding) : RecyclerView.ViewHolder(binding.root)
}
