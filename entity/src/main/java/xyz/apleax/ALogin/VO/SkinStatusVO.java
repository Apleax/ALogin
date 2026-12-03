package xyz.apleax.ALogin.VO;

/**
 * 皮肤处理状态
 *
 * @param status    状态：IDLE（没上传过）/ QUEUED（已提交排队）/ PROCESSING（生成中）/ SUCCESS / FAILED
 * @param eta       预计剩余毫秒，MineSkin 未给出时为 null
 * @param message   失败原因，其余情况为 null
 * @param updatedAt 最近一次状态变更时间（epoch 毫秒），从未上传过为 0
 * @param libraryId 处理成功后指向的衣柜条目 id，其余情况为 null
 * @author Apleax
 */
public record SkinStatusVO(String status, Long eta, String message, long updatedAt, String libraryId) {
    public static final String IDLE = "IDLE";
    public static final String QUEUED = "QUEUED";
    public static final String PROCESSING = "PROCESSING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";

    /**
     * 从未上传过的初始状态
     */
    public static SkinStatusVO idle() {
        return new SkinStatusVO(IDLE, null, null, 0L, null);
    }
}
