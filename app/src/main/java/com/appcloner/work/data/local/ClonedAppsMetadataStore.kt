package com.appcloner.work.data.local

import android.content.Context
import com.appcloner.work.data.model.MainProfileCloneRecord
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists records of standalone multi-clones installed on the Main Profile.
 */
class ClonedAppsMetadataStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getClonedRecords(): List<MainProfileCloneRecord> {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    add(
                        MainProfileCloneRecord(
                            clonedPackageName = obj.getString("clonedPackageName"),
                            originalPackageName = obj.getString("originalPackageName"),
                            cloneIndex = obj.optInt("cloneIndex", 1),
                            appName = obj.optString("appName", obj.getString("clonedPackageName")),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun upsertCloneRecord(record: MainProfileCloneRecord) {
        val updated = getClonedRecords()
            .filterNot { it.clonedPackageName == record.clonedPackageName } + record
        saveAll(updated)
    }

    fun removeCloneRecord(clonedPackageName: String) {
        val updated = getClonedRecords().filterNot { it.clonedPackageName == clonedPackageName }
        saveAll(updated)
    }

    fun replaceRecords(records: List<MainProfileCloneRecord>) {
        saveAll(records)
    }

    private fun saveAll(records: List<MainProfileCloneRecord>) {
        val array = JSONArray()
        records.forEach { rec ->
            array.put(
                JSONObject().apply {
                    put("clonedPackageName", rec.clonedPackageName)
                    put("originalPackageName", rec.originalPackageName)
                    put("cloneIndex", rec.cloneIndex)
                    put("appName", rec.appName)
                },
            )
        }
        prefs.edit().putString(KEY_RECORDS, array.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "app_cloner_main_clones"
        private const val KEY_RECORDS = "main_clone_records_json"
    }
}
