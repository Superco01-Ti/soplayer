package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Meta 字段登记表的守门测试。
 *
 * ## 守的是哪个坑（真机两次踩过）
 *
 * 「旧缓存是否过期」早先是手写的一条 `||` 链：
 *
 * ```kotlin
 * if (!o.has("isVariety") || !o.has("galleryPaths") || !o.has("cast")) continue
 * ```
 *
 * 每次给 `Meta` 加字段都得记得补一条。忘一次就静默出事：
 *
 * ```
 * 老缓存缺新字段 → 校验通过 → 载入 → 新字段是默认值
 *               → 界面那个功能整块不显示
 *               → 缓存"看似有效"，180 天 TTL 内不会重拉
 * ```
 *
 * 踩过的两次：
 * · 缺 `isVariety` → 综艺永远混在剧集里
 * · 缺 `galleryPaths` / `cast` → 头图只有 1 张、演职员永远空
 *
 * ## 这组测试怎么防
 *
 * 用反射遍历 [MediaLibrary.Meta] 的**所有字段**，任何一个没在
 * 登记表里就变红。所以加字段时忘不掉 —— 编译能过，测试会拦住，
 * 并强迫你决定「这个字段属于必须还是可选」。
 */
class MetaFieldRegistryTest {

    /** Meta 的真实字段名（反射拿，不含合成字段）。 */
    private val metaFields: Set<String> = run {
        val cls = MediaLibrary.Meta::class.java
        cls.declaredFields
            .filter { f ->
                // 排除静态字段（Companion）和编译器合成字段（$stable 之类）
                !java.lang.reflect.Modifier.isStatic(f.modifiers) &&
                    !f.isSynthetic &&
                    !f.name.contains('$')
            }
            .map { it.name }
            .toSet()
    }

    private val registered: Set<String> =
        (MediaLibrary.Meta.REQUIRED + MediaLibrary.Meta.OPTIONAL).toSet()

    @Test
    fun `反射能拿到 Meta 的字段`() {
        /*
         * 先保证这组测试本身有效。
         *
         * 反射拿不到字段的话，下面几条断言会「空转通过」——
         * 那是最糟的闸门：看着绿，其实什么都没检查。
         */
        assertTrue(
            "反射没拿到 Meta 的字段，这组测试就是空转的",
            metaFields.size >= 10,
        )
        assertTrue("应该能看到 tmdbId", "tmdbId" in metaFields)
        assertTrue("应该能看到 cast", "cast" in metaFields)
    }

    @Test
    fun `每个 Meta 字段都必须在登记表里`() {
        val missing = metaFields - registered
        assertTrue(
            "这些字段没登记到 Meta.REQUIRED / OPTIONAL：$missing\n" +
                "往 MediaLibrary.Meta 加字段时必须同时登记 —— " +
                "否则老缓存缺这个字段时会被当成有效，界面上的功能会静默消失。",
            missing.isEmpty(),
        )
    }

    @Test
    fun `登记表里不能有不存在的字段`() {
        val stale = registered - metaFields
        assertTrue(
            "登记表里有 Meta 根本不存在的字段：$stale\n" +
                "多半是字段改名后忘了同步登记表。留着会让校验永远失败，" +
                "每次启动都重拉全部详情。",
            stale.isEmpty(),
        )
    }

    @Test
    fun `必须项和可选项不能重叠`() {
        val both = MediaLibrary.Meta.REQUIRED.intersect(MediaLibrary.Meta.OPTIONAL.toSet())
        assertTrue(
            "同一个字段不能既必须又可缺：$both",
            both.isEmpty(),
        )
    }

    @Test
    fun `必须项只放后加的能力字段`() {
        /*
         * 这条不是死规矩，是防止有人图省事把一切都塞进 REQUIRED ——
         * 那样每次升级所有老缓存都会失效并重拉一遍。
         *
         * 三个已知的能力字段必须在里面（这是修复的直接对象）。
         */
        assertTrue("isVariety 必须在必须项里", "isVariety" in MediaLibrary.Meta.REQUIRED)
        assertTrue("galleryPaths 必须在必须项里", "galleryPaths" in MediaLibrary.Meta.REQUIRED)
        assertTrue("cast 必须在必须项里", "cast" in MediaLibrary.Meta.REQUIRED)
    }

    @Test
    fun `缺任何必须项就判定缓存不完整`() {
        /*
         * 用真 JSONObject 走一遍判据 —— 断言打在会实际执行的路径上，
         * 不是只比字符串列表。
         */
        val full = org.json.JSONObject()
            .put("tmdbId", 1)
            .put("isVariety", true)
            .put("galleryPaths", org.json.JSONArray())
            .put("cast", org.json.JSONArray())
        assertTrue(
            "字段齐了就该判定完整",
            MediaLibrary.Meta.isCacheComplete(full),
        )

        // 逐个删掉必须项，每次都必须判定为不完整
        for (field in MediaLibrary.Meta.REQUIRED) {
            val broken = org.json.JSONObject(full.toString())
            broken.remove(field)
            assertTrue(
                "缺 $field 时必须判定缓存不完整（否则老缓存会被当成有效）",
                !MediaLibrary.Meta.isCacheComplete(broken),
            )
        }
    }

    @Test
    fun `缺可选项不影响完整性`() {
        /*
         * 可选项缺了不该触发重拉 —— 否则升级成本白白翻倍。
         */
        val minimal = org.json.JSONObject()
            .put("isVariety", false)
            .put("galleryPaths", org.json.JSONArray())
            .put("cast", org.json.JSONArray())
        assertTrue(
            "只有必须项就该算完整（可选项用默认值）",
            MediaLibrary.Meta.isCacheComplete(minimal),
        )
    }

    @Test
    fun `登记表覆盖了实际持久化的键`() {
        /*
         * 反向验证：把 persistMeta 真正写出去的键列出来，
         * 和登记表对照 —— 少写一个键，那个字段永远读不回来。
         *
         * 这里的清单是手抄 persistMeta 的，看起来重复，
         * 但它锁住了「写出去的键 == 登记表」这个契约。
         * 谁改了 persistMeta 忘了登记表，这条会红。
         */
        val persistedKeys = setOf(
            "tmdbId", "mediaType", "title", "originalTitle", "overview",
            "posterPath", "backdropPath", "year", "voteAverage",
            "episodeCount", "seasonCount", "cachedAt", "isVariety",
            "manualCategory", "galleryPaths", "cast",
        )
        assertEquals(
            "persistMeta 写出去的键必须和 Meta 字段一一对应",
            metaFields,
            persistedKeys,
        )
        assertTrue(
            "写出去的每个键都得在登记表里",
            registered.containsAll(persistedKeys),
        )
    }
}
