package tk.glucodata.data.journal

import tk.glucodata.CgmProvenanceStore

/** Caller owns the Room transaction. All numeric IDs belong to the exporting database. */
internal data class JournalMerge(
    val entries: Int = 0, val foods: Int = 0, val presets: Int = 0,
    val repeated: Int = 0, val conflicts: Int = 0, val entryIds: Map<Long,Long> = emptyMap(),
    val foodIds: Map<Long,Long> = emptyMap()
) {
    fun label() = "日志新增 $entries · 重复 $repeated · 冲突或已删 $conflicts · 食物新增 $foods · 预设新增 $presets"
}

internal object JournalRestore {
    private data class Mapping(val ids: Map<Long,Long>,val added: Int)

    private suspend fun <T> mapDefinitions(
        local: List<T>, incoming: List<T>, id: (T)->Long, identity: (T)->T,
        insert: suspend (T,Long)->Long
    ): Mapping {
        val known=local.associate { identity(it) to id(it) }.toMutableMap()
        val occupied=local.mapTo(hashSetOf(),id)
        val result=mutableMapOf<Long,Long>()
        var added=0
        for ((key,group) in incoming.groupBy(id)) {
            val versions=group.distinctBy(identity)
            if (key!=0L && versions.size>1) continue // Ambiguous reference. Never guess.
            for (row in versions) {
                val normalized=identity(row)
                val dest=known[normalized] ?: insert(row,if (key in occupied) 0L else key).also {
                    check(it!=-1L)
                    known[normalized]=it
                    occupied.add(it)
                    added++
                }
                if (key!=0L) result[key]=dest
            }
        }
        return Mapping(result,added)
    }

    suspend fun merge(dao: JournalDao, entries: List<JournalEntryEntity>, foods: List<JournalFoodEntity>,
                      presets: List<JournalInsulinPresetEntity>): JournalMerge {
        if (entries.isEmpty() && foods.isEmpty() && presets.isEmpty()) return JournalMerge()
        val foodMap=mapDefinitions(dao.getFoods(),foods,{it.id},
            {it.copy(id=0,sortOrder=0,createdAt=0,updatedAt=0)}) { row,id ->
            dao.insertFoodsIfAbsent(listOf(row.copy(id=id))).single()
        }
        val presetMap=mapDefinitions(dao.getInsulinPresets(),presets,{it.id},
            {it.copy(id=0,sortOrder=0)}) { row,id ->
            dao.insertPresetsIfAbsent(listOf(row.copy(id=id))).single()
        }
        val old=dao.getEntries()
        val byNumber=old.associateBy { it.id }.toMutableMap()
        val byKey=old.mapNotNull { e -> e.recoveryId?.let { it to e } }.toMap().toMutableMap()
        val bySource=old.mapNotNull { e -> e.sourceRecordId?.let { it to e } }.toMap().toMutableMap()
        val tombstones=dao.getCloneJournalTombstones()
        val removedIds=tombstones.mapTo(hashSetOf()) { it.entryId }
        val deleted=tombstones.mapNotNullTo(hashSetOf()) { it.recoveryId }
        val ids=mutableMapOf<Long,Long>()
        var added=0
        var repeated=0
        var conflicts=0
        val ambiguous=entries.groupingBy { it.id }.eachCount().filterValues { it>1 }.keys
        for (row in entries) {
            val food=row.foodId?.let(foodMap.ids::get)
            val preset=row.insulinPresetId?.let(presetMap.ids::get)
            if ((row.foodId!=null && food==null) || (row.insulinPresetId!=null && preset==null)) {
                conflicts++
                continue
            }
            // A legacy file can lack a recovery key. Derive a repeatable identity from
            // its contents and mapped references. Never infer equality by local row ID.
            val entry=row.copy(foodId=food,insulinPresetId=preset)
            val key=entry.recoveryId ?: CgmProvenanceStore.digest("legacy-journal-v1:$entry").take(32)
            if (key in deleted || dao.getRecoveryJournalTombstoneByRecoveryId(key)!=null ||
                (entry.recoveryId==null && entry.id in removedIds)) {
                conflicts++
                continue
            }
            val sameNumber=byNumber[row.id]
            val known=byKey[key] ?: row.sourceRecordId?.let(bySource::get) ?:
                sameNumber?.takeIf { (row.recoveryId==null || it.recoveryId==null) &&
                    it.copy(recoveryId=null)==entry.copy(recoveryId=null) }
            if (known!=null) {
                if (known.copy(id=row.id,recoveryId=key)==entry.copy(recoveryId=key)) {
                    if (row.id !in ambiguous && row.id!=0L) ids[row.id]=known.id
                    repeated++
                } else conflicts++
                continue
            }
            val desired=if (sameNumber==null && row.id !in removedIds) row.id else 0L
            val candidate=entry.copy(id=desired,recoveryId=key)
            val localId=dao.insertEntriesIfAbsent(listOf(candidate)).single()
            if (localId==-1L) { conflicts++; continue }
            val saved=candidate.copy(id=localId)
            byNumber[localId]=saved
            byKey[key]=saved
            saved.sourceRecordId?.let { bySource[it]=saved }
            if (row.id !in ambiguous && row.id!=0L) ids[row.id]=localId
            added++
        }
        return JournalMerge(added,foodMap.added,presetMap.added,repeated,conflicts,ids,foodMap.ids)
    }
}
