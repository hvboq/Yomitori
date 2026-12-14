package mihon.source.aidoku

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

internal class AidokuListingFilter(
    val listings: List<AidokuListing>,
) : Filter.Select<String>(
    name = "Listing",
    values = (listOf("Default") + listings.map { it.name }).toTypedArray(),
    state = 0,
) {
    fun selectedListing(): AidokuListing? {
        if (state <= 0) return null
        return listings.getOrNull(state - 1)
    }
}

internal class AidokuTextFilter(
    val def: AixFilterDef,
) : Filter.Text(
    name = def.title ?: def.placeholder ?: def.effectiveId,
    state = (def.default as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "",
)

internal class AidokuSortFilter(
    val def: AixFilterDef,
    defaultSelection: Selection?,
) : Filter.Sort(
    name = def.title ?: "Sort",
    values = def.options.orEmpty().toTypedArray(),
    state = defaultSelection,
)

internal class AidokuCheckFilter(
    val def: AixFilterDef,
    val defaultValue: Boolean?,
) : Filter.CheckBox(
    name = def.name ?: def.title ?: def.effectiveId,
    state = defaultValue ?: false,
)

internal class AidokuTriCheckFilter(
    val def: AixFilterDef,
    defaultState: Int,
) : Filter.TriState(
    name = def.name ?: def.title ?: def.effectiveId,
    state = defaultState,
)

internal class AidokuSelectFilter(
    val def: AixFilterDef,
    val optionIds: List<String>,
    defaultIndex: Int,
) : Filter.Select<String>(
    name = def.title ?: def.effectiveId,
    values = def.options.orEmpty().toTypedArray(),
    state = defaultIndex,
)

internal class AidokuMultiCheckOption(
    val rawId: String,
    name: String,
    defaultChecked: Boolean,
) : Filter.CheckBox(name, defaultChecked)

internal class AidokuMultiTriOption(
    val rawId: String,
    name: String,
    defaultState: Int,
) : Filter.TriState(name, defaultState)

internal class AidokuMultiSelectCheckGroup(
    val def: AixFilterDef,
    options: List<AidokuMultiCheckOption>,
) : Filter.Group<AidokuMultiCheckOption>(
    name = def.title ?: def.effectiveId,
    state = options,
)

internal class AidokuMultiSelectTriGroup(
    val def: AixFilterDef,
    options: List<AidokuMultiTriOption>,
) : Filter.Group<AidokuMultiTriOption>(
    name = def.title ?: def.effectiveId,
    state = options,
)

internal class AidokuRangeEndpointFilter(
    name: String,
) : Filter.Text(name, "")

internal class AidokuRangeGroup(
    val def: AixFilterDef,
    boundsLabel: String,
) : Filter.Group<AidokuRangeEndpointFilter>(
    name = buildString {
        append(def.title ?: def.effectiveId)
        if (boundsLabel.isNotEmpty()) {
            append(" (")
            append(boundsLabel)
            append(")")
        }
    },
    state = listOf(
        AidokuRangeEndpointFilter("From"),
        AidokuRangeEndpointFilter("To"),
    ),
)

internal class AidokuNoteFilter(
    text: String,
) : Filter.Header(text)

internal object AidokuFilterMapper {

    fun toMihonFilterList(
        defs: List<AixFilterDef>,
        listings: List<AidokuListing> = emptyList(),
    ): FilterList {
        val items = ArrayList<Filter<*>>(defs.size + 1)
        if (listings.size > 1) {
            items.add(AidokuListingFilter(listings))
        }
        for (def in defs) {
            mapSingleFilter(def)?.let(items::add)
        }
        return FilterList(items)
    }

    fun fromMihonFilterList(
        filters: FilterList,
        hasQuery: Boolean,
        hidesFiltersWhileSearching: Boolean,
    ): Pair<AidokuListing?, List<AidokuFilterValue>> {
        var selectedListing: AidokuListing? = null
        val values = ArrayList<AidokuFilterValue>()

        for (filter in filters) {
            if (filter is AidokuListingFilter) {
                if (!hasQuery) {
                    selectedListing = filter.selectedListing()
                }
                continue
            }
            if (hasQuery && hidesFiltersWhileSearching) {
                continue
            }
            when (filter) {
                is AidokuTextFilter -> {
                    val trimmed = filter.state
                    if (trimmed.isNotEmpty()) {
                        values.add(AidokuFilterValue.Text(filter.def.effectiveId, trimmed))
                    }
                }
                is AidokuSortFilter -> {
                    val sel = filter.state
                    val optionCount = filter.values.size
                    if (sel != null && optionCount > 0) {
                        val safeIdx = sel.index.coerceIn(0, optionCount - 1)
                        val ascending = if (filter.def.canAscend == false) false else sel.ascending
                        values.add(
                            AidokuFilterValue.Sort(
                                id = filter.def.effectiveId,
                                index = safeIdx,
                                ascending = ascending,
                            ),
                        )
                    }
                }
                is AidokuTriCheckFilter -> {
                    when (filter.state) {
                        Filter.TriState.STATE_INCLUDE -> {
                            values.add(AidokuFilterValue.Check(filter.def.effectiveId, 1))
                        }
                        Filter.TriState.STATE_EXCLUDE -> {
                            values.add(AidokuFilterValue.Check(filter.def.effectiveId, 2))
                        }
                    }
                }
                is AidokuCheckFilter -> {
                    if (filter.state) {
                        values.add(AidokuFilterValue.Check(filter.def.effectiveId, 1))
                    } else if (filter.defaultValue == true) {
                        values.add(AidokuFilterValue.Check(filter.def.effectiveId, 0))
                    }
                }
                is AidokuSelectFilter -> {
                    val ids = filter.optionIds
                    val idx = filter.state
                    if (idx in ids.indices) {
                        values.add(AidokuFilterValue.Select(filter.def.effectiveId, ids[idx]))
                    }
                }
                is AidokuMultiSelectCheckGroup -> {
                    val included = filter.state.filter { it.state }.map { it.rawId }
                    if (
                        included.isNotEmpty() ||
                        !filter.def.defaultIncluded.isNullOrEmpty() ||
                        !filter.def.defaultExcluded.isNullOrEmpty()
                    ) {
                        values.add(
                            AidokuFilterValue.MultiSelect(
                                id = filter.def.effectiveId,
                                included = included,
                                excluded = emptyList(),
                            ),
                        )
                    }
                }
                is AidokuMultiSelectTriGroup -> {
                    val included = filter.state.filter { it.isIncluded() }.map { it.rawId }
                    val excluded = filter.state.filter { it.isExcluded() }.map { it.rawId }
                    if (
                        included.isNotEmpty() ||
                        excluded.isNotEmpty() ||
                        !filter.def.defaultIncluded.isNullOrEmpty() ||
                        !filter.def.defaultExcluded.isNullOrEmpty()
                    ) {
                        values.add(
                            AidokuFilterValue.MultiSelect(
                                id = filter.def.effectiveId,
                                included = included,
                                excluded = excluded,
                            ),
                        )
                    }
                }
                is AidokuRangeGroup -> {
                    val from = filter.state.getOrNull(0)?.state?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() }
                    val to = filter.state.getOrNull(1)?.state?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() }
                    if (from != null || to != null) {
                        values.add(AidokuFilterValue.Range(filter.def.effectiveId, from, to))
                    }
                }
                else -> Unit
            }
        }
        return selectedListing to values
    }

    private fun mapSingleFilter(def: AixFilterDef): Filter<*>? {
        return when (def.type) {
            "text" -> AidokuTextFilter(def)
            "sort" -> {
                val options = def.options.orEmpty()
                if (options.isEmpty()) return null
                val sortDefault = parseSortDefault(def.default, options.size, def.canAscend != false)
                AidokuSortFilter(def, sortDefault)
            }
            "check" -> {
                val defBool = (def.default as? JsonPrimitive)?.booleanOrNull
                if (def.canExclude == true) {
                    val initial = if (defBool == true) Filter.TriState.STATE_INCLUDE else Filter.TriState.STATE_IGNORE
                    AidokuTriCheckFilter(def, initial)
                } else {
                    AidokuCheckFilter(def, defBool)
                }
            }
            "select" -> {
                val options = def.options.orEmpty()
                if (options.isEmpty()) return null
                val ids = normalizeIds(options, def.ids)
                val defIdx = resolveSelectDefault(def.default, options, ids)
                AidokuSelectFilter(def, ids, defIdx)
            }
            "multi-select" -> {
                val options = def.options.orEmpty()
                if (options.isEmpty()) return null
                val ids = normalizeIds(options, def.ids)
                val defaultIncluded = def.defaultIncluded.orEmpty().toSet()
                val defaultExcluded = def.defaultExcluded.orEmpty().toSet()
                if (def.canExclude == true) {
                    val children = options.indices.map { i ->
                        val rawId = ids[i]
                        val state = when {
                            rawId in defaultIncluded -> Filter.TriState.STATE_INCLUDE
                            rawId in defaultExcluded -> Filter.TriState.STATE_EXCLUDE
                            else -> Filter.TriState.STATE_IGNORE
                        }
                        AidokuMultiTriOption(rawId, options[i], state)
                    }
                    AidokuMultiSelectTriGroup(def, children)
                } else {
                    val children = options.indices.map { i ->
                        val rawId = ids[i]
                        AidokuMultiCheckOption(rawId, options[i], rawId in defaultIncluded)
                    }
                    AidokuMultiSelectCheckGroup(def, children)
                }
            }
            "range" -> {
                val label = buildString {
                    def.min?.let { append(formatRangeNum(it, def.decimal == true)) }
                    if (def.min != null || def.max != null) append("–")
                    def.max?.let { append(formatRangeNum(it, def.decimal == true)) }
                }
                AidokuRangeGroup(def, label)
            }
            "note" -> {
                val note = def.text ?: def.title ?: return null
                AidokuNoteFilter(note)
            }
            else -> null
        }
    }

    private fun parseSortDefault(
        elem: kotlinx.serialization.json.JsonElement?,
        optionCount: Int,
        canAscend: Boolean,
    ): Filter.Sort.Selection {
        val obj = elem as? JsonObject ?: return Filter.Sort.Selection(0, false)
        val idx = (obj["index"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, optionCount - 1) ?: 0
        val asc = if (canAscend) (obj["ascending"] as? JsonPrimitive)?.booleanOrNull ?: false else false
        return Filter.Sort.Selection(idx, asc)
    }

    private fun resolveSelectDefault(
        elem: kotlinx.serialization.json.JsonElement?,
        options: List<String>,
        ids: List<String>,
    ): Int {
        val prim = elem as? JsonPrimitive ?: return 0
        val str = prim.content
        val byId = ids.indexOf(str)
        if (byId >= 0) return byId
        val byOption = options.indexOf(str)
        if (byOption >= 0) return byOption
        val intIdx = prim.intOrNull
        if (intIdx != null && intIdx in options.indices) return intIdx
        return 0
    }

    private fun normalizeIds(options: List<String>, ids: List<String>?): List<String> {
        if (ids == null) return options
        return List(options.size) { i -> ids.getOrNull(i) ?: options[i] }
    }

    private fun formatRangeNum(value: Float, decimal: Boolean): String {
        return if (!decimal || value % 1f == 0f) {
            value.toInt().toString()
        } else {
            value.toString()
        }
    }
}
