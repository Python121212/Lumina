package com.lumina.search

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.lumina.search.index.SearchResult

/** 端末内検索の結果一覧。 */
class SearchResultsAdapter(
    private val onClick: (SearchResult) -> Unit
) : RecyclerView.Adapter<SearchResultsAdapter.Holder>() {

    private val items = ArrayList<SearchResult>()

    fun submit(results: List<SearchResult>) {
        items.clear()
        items.addAll(results)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_search_result, parent, false)
        return Holder(view, onClick)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    class Holder(
        view: View,
        private val onClick: (SearchResult) -> Unit
    ) : RecyclerView.ViewHolder(view) {

        private val title: TextView = view.findViewById(R.id.resultTitle)
        private val url: TextView = view.findViewById(R.id.resultUrl)
        private val snippet: TextView = view.findViewById(R.id.resultSnippet)

        fun bind(result: SearchResult) {
            title.text = result.title
            url.text = result.url
            snippet.text = result.snippet
            snippet.visibility = if (result.snippet.isEmpty()) View.GONE else View.VISIBLE
            itemView.setOnClickListener { onClick(result) }
        }
    }
}
