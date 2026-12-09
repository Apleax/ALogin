package xyz.apleax.ALogin.VO;

import java.util.List;

/**
 * 皮肤衣柜
 *
 * @param limit    衣柜上限
 * @param activeId 正在使用的那一条的 id，衣柜为空或当前皮肤不在衣柜里时为 null
 * @param items    条目，按创建时间升序
 * @author Apleax
 */
public record SkinLibraryVO(int limit, String activeId, List<Item> items) {
    /**
     * 衣柜条目
     *
     * @param id        条目 id（字符串，避免前端 JS 因超过 2^53 丢精度）
     * @param active    是否是当前使用的那一条
     * @param skinUuid  MineSkin 皮肤 UUID
     * @param createdAt 创建时间（epoch 毫秒）
     * @param preview   预览图地址（相对站点根）
     * @param download  原始皮肤下载地址（相对站点根）
     */
    public record Item(String id, boolean active, String skinUuid, long createdAt, String preview, String download) {
    }
}
