package vn.xiaoxin.optimizer.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import vn.xiaoxin.optimizer.R
import vn.xiaoxin.optimizer.data.AppInstallState
import vn.xiaoxin.optimizer.data.AppItemUi
import vn.xiaoxin.optimizer.data.SafetyLevel
import vn.xiaoxin.optimizer.databinding.ItemBloatAppBinding

class BloatAppAdapter(
    private val onSelectionChanged: () -> Unit
) : RecyclerView.Adapter<BloatAppAdapter.ViewHolder>() {

    private val items = mutableListOf<AppItemUi>()

    fun submitList(newItems: List<AppItemUi>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun getCurrentItems(): List<AppItemUi> = items

    inner class ViewHolder(val binding: ItemBloatAppBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBloatAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val ctx = holder.itemView.context

        with(holder.binding) {
            tvAppName.text = item.displayName
            tvPackageName.text = item.packageName
            tvDescription.text = item.description

            // Safety badge
            when (item.safetyLevel) {
                SafetyLevel.RECOMMENDED -> {
                    tvBadgeSafety.text = "Khuyên xóa"
                    tvBadgeSafety.setTextColor(ContextCompat.getColor(ctx, R.color.accent_green))
                }
                SafetyLevel.CAUTION -> {
                    tvBadgeSafety.text = "Cần app thay thế"
                    tvBadgeSafety.setTextColor(ContextCompat.getColor(ctx, R.color.accent_amber))
                }
                SafetyLevel.USER_SCAN -> {
                    tvBadgeSafety.text = "App trên máy"
                    tvBadgeSafety.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                }
            }

            // State badge
            when (item.state) {
                AppInstallState.ACTIVE -> {
                    tvBadgeState.text = "Đang cài"
                    tvBadgeState.setTextColor(ContextCompat.getColor(ctx, R.color.accent_blue))
                }
                AppInstallState.DISABLED -> {
                    tvBadgeState.text = "Đã đóng băng"
                    tvBadgeState.setTextColor(ContextCompat.getColor(ctx, R.color.accent_amber))
                }
                AppInstallState.UNINSTALLED -> {
                    tvBadgeState.text = "Đã gỡ (User 0)"
                    tvBadgeState.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                }
            }

            // Icon
            val iconDrawable = try {
                ctx.packageManager.getApplicationIcon(item.packageName)
            } catch (_: Throwable) {
                ContextCompat.getDrawable(ctx, R.mipmap.ic_launcher)
            }
            ivAppIcon.setImageDrawable(iconDrawable)

            cbSelect.setOnCheckedChangeListener(null)
            cbSelect.isChecked = item.isSelected

            val toggleAction = {
                item.isSelected = !item.isSelected
                cbSelect.isChecked = item.isSelected
                onSelectionChanged()
            }

            cardApp.setOnClickListener { toggleAction() }
            cbSelect.setOnClickListener {
                item.isSelected = cbSelect.isChecked
                onSelectionChanged()
            }
        }
    }
}
