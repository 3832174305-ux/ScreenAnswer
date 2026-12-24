package com.example.screenanswer

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** One flat row of the lazily built bank list. */
sealed class BankRow {
    object Header : BankRow()
    data class SourceRow(val source: BankSource, val expanded: Boolean) : BankRow()
    data class CategoryRow(
        val source: String,
        val name: String,
        val count: Int,
        val expanded: Boolean
    ) : BankRow()
    data class QuestionRow(
        val number: Int,
        val question: Question,
        val selected: Boolean,
        val selectionMode: Boolean
    ) : BankRow()
    data class MoreRow(val source: String, val category: String, val remaining: Int) : BankRow()
    data class EmptyRow(val text: String) : BankRow()
}

class BankAdapter(
    private val headerView: View,
    private val listener: Listener
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface Listener {
        fun onToggleSource(source: String)
        fun onToggleCategory(source: String, category: String)
        fun onLoadMore(source: String, category: String)
        fun onSourceLongPress(source: BankSource)
        fun onCategoryLongPress(source: String, category: String)
        fun onQuestionTap(question: Question)
        fun onQuestionLongPress(question: Question)
        fun onEditAnswer(question: Question)
        fun onDeleteQuestion(question: Question)
    }

    private val rows = mutableListOf<BankRow>()

    fun submit(items: List<BankRow>) {
        rows.clear()
        rows.addAll(items)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is BankRow.Header -> TYPE_HEADER
        is BankRow.SourceRow -> TYPE_SOURCE
        is BankRow.CategoryRow -> TYPE_CATEGORY
        is BankRow.QuestionRow -> TYPE_QUESTION
        is BankRow.MoreRow -> TYPE_MORE
        is BankRow.EmptyRow -> TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(headerView)
            TYPE_SOURCE -> SourceHolder(inflater.inflate(R.layout.item_bank_source, parent, false))
            TYPE_CATEGORY -> CategoryHolder(inflater.inflate(R.layout.item_bank_category, parent, false))
            TYPE_QUESTION -> QuestionHolder(inflater.inflate(R.layout.item_bank_question, parent, false))
            TYPE_MORE -> MoreHolder(inflater.inflate(R.layout.item_bank_more, parent, false))
            else -> EmptyHolder(TextView(parent.context).apply {
                setTextColor(Color.parseColor("#999999"))
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding(0, 40, 0, 40)
            })
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is BankRow.Header -> Unit
            is BankRow.SourceRow -> (holder as SourceHolder).bind(row)
            is BankRow.CategoryRow -> (holder as CategoryHolder).bind(row)
            is BankRow.QuestionRow -> (holder as QuestionHolder).bind(row)
            is BankRow.MoreRow -> (holder as MoreHolder).bind(row)
            is BankRow.EmptyRow -> (holder as EmptyHolder).bind(row)
        }
    }

    private inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view)

    private inner class SourceHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.tv_source_name)
        private val meta: TextView = view.findViewById(R.id.tv_source_meta)
        private val arrow: TextView = view.findViewById(R.id.tv_source_arrow)

        fun bind(row: BankRow.SourceRow) {
            name.text = row.source.name
            meta.text = buildString {
                append("${row.source.count} 题 · ${row.source.categories.size} 个分类")
                if (row.source.importedAt > 0) {
                    append(" · ")
                    append(BankAdapter.formatTime(row.source.importedAt))
                }
            }
            arrow.text = if (row.expanded) "▾" else "▸"
            itemView.background = cardBackground(Color.parseColor("#FFFFFF"))
            itemView.setOnClickListener { listener.onToggleSource(row.source.name) }
            itemView.setOnLongClickListener {
                listener.onSourceLongPress(row.source)
                true
            }
        }
    }

    private inner class CategoryHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.tv_category_name)
        private val count: TextView = view.findViewById(R.id.tv_category_count)
        private val arrow: TextView = view.findViewById(R.id.tv_category_arrow)

        fun bind(row: BankRow.CategoryRow) {
            title.text = row.name
            count.text = "${row.count} 题"
            arrow.text = if (row.expanded) "▾" else "▸"
            itemView.setOnClickListener { listener.onToggleCategory(row.source, row.name) }
            itemView.setOnLongClickListener {
                listener.onCategoryLongPress(row.source, row.name)
                true
            }
        }
    }

    private inner class QuestionHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val head: TextView = view.findViewById(R.id.tv_q_head)
        private val check: TextView = view.findViewById(R.id.tv_q_check)
        private val stem: TextView = view.findViewById(R.id.tv_q_stem)
        private val options: LinearLayout = view.findViewById(R.id.ll_q_options)
        private val answer: TextView = view.findViewById(R.id.tv_q_answer)
        private val tags: TextView = view.findViewById(R.id.tv_q_tags)
        private val edit: TextView = view.findViewById(R.id.tv_q_edit)
        private val delete: TextView = view.findViewById(R.id.tv_q_delete)

        fun bind(row: BankRow.QuestionRow) {
            val item = row.question
            head.text = "#${row.number} · ${BankAdapter.typeName(item.type)} · " +
                "${item.source.ifBlank { "未分组" }} / ${item.category.ifBlank { "未分类" }}"
            stem.text = item.question

            options.removeAllViews()
            item.options.forEachIndexed { index, option ->
                val letter = ('A' + index).toString()
                options.addView(TextView(itemView.context).apply {
                    text = "$letter. $option"
                    textSize = 14f
                    setTextColor(
                        if (item.answer.contains(letter)) {
                            Color.parseColor("#137333")
                        } else {
                            Color.parseColor("#444444")
                        }
                    )
                    setPadding(0, dp(2), 0, dp(2))
                })
            }
            if (item.type == "blank") {
                answer.text = "答案：${item.answer}"
            } else {
                val detail = item.answer.toList().joinToString("  ") { letter ->
                    val text = item.options.getOrNull(letter - 'A').orEmpty()
                    if (text.isBlank()) letter.toString() else "$letter. $text"
                }
                answer.text = "答案：${item.answer}  $detail"
            }
            val tagText = (item.tags.ifEmpty { item.keywords }).joinToString("、")
            tags.text = if (tagText.isBlank()) "" else "标签：$tagText"
            tags.visibility = if (tagText.isBlank()) View.GONE else View.VISIBLE

            check.visibility = if (row.selectionMode) View.VISIBLE else View.GONE
            check.text = if (row.selected) "☑" else "☐"
            itemView.background = cardBackground(
                if (row.selected) Color.parseColor("#E6F0FF") else Color.parseColor("#FFFFFF")
            )

            itemView.setOnClickListener {
                if (row.selectionMode) listener.onQuestionTap(item)
            }
            itemView.setOnLongClickListener {
                listener.onQuestionLongPress(item)
                true
            }
            edit.visibility = if (row.selectionMode) View.GONE else View.VISIBLE
            delete.visibility = if (row.selectionMode) View.GONE else View.VISIBLE
            edit.setOnClickListener { listener.onEditAnswer(item) }
            delete.setOnClickListener { listener.onDeleteQuestion(item) }
        }
    }

    private inner class MoreHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val more: TextView = view.findViewById(R.id.tv_more)

        fun bind(row: BankRow.MoreRow) {
            more.text = "还有 ${row.remaining} 题，点击加载更多"
            more.setOnClickListener { listener.onLoadMore(row.source, row.category) }
        }
    }

    private inner class EmptyHolder(view: TextView) : RecyclerView.ViewHolder(view) {
        fun bind(row: BankRow.EmptyRow) {
            (itemView as TextView).text = row.text
        }
    }

    private fun cardBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(12).toFloat()
        setColor(color)
        setStroke(dp(1), Color.parseColor("#EDEEF0"))
    }

    private fun dp(value: Int): Int =
        (value * headerView.resources.displayMetrics.density).toInt()

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_SOURCE = 1
        private const val TYPE_CATEGORY = 2
        private const val TYPE_QUESTION = 3
        private const val TYPE_MORE = 4
        private const val TYPE_EMPTY = 5

        fun typeName(type: String): String = when (type) {
            "single" -> "单选题"
            "multiple" -> "多选题"
            else -> "填空题"
        }

        fun formatTime(time: Long): String {
            val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            return format.format(java.util.Date(time))
        }
    }
}
