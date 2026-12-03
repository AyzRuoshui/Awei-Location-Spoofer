package com.awei.spoofer.data

/**
 * 全自动自动化的任务阶段枚举（1.1.114 新增，P1 任务可靠性）。
 *
 * 【为什么需要】
 * 此前 App 只把阶段写成一个中文字符串（`Prefs.autopilotStage`），且只存在内存里。
 * 由此带来三个问题：
 *   1. 进程被系统 kill 后阶段全丢，服务端只能 grep app.log 尾行去猜；
 *   2. 服务端判定结果靠中文字符串包含匹配（"熔断"/"失败"/"急停"...），
 *      漏判、误判都很常见；
 *   3. 无法区分「还在下发」和「已经托管给手机」两个阶段。
 *
 * 【约定】
 * - 枚举名是**对外协议**：服务端 `/api/status` 会直接读 SharedPreferences 里
 *   `autopilot_phase` 的值（即 [name]），所以**不要随便改名**，
 *   改名等于改协议、会让服务端读到未知值。
 * - 新增阶段时同步更新服务端 `awei_api.py` 的 `JOB_ACTIVE_STATES` 判定。
 *
 * 【与服务端状态的对应关系】
 * | JobPhase        | 服务端 status | 含义                         |
 * |-----------------|---------------|------------------------------|
 * | IDLE            | -             | 空闲，没有任务               |
 * | PREPARING       | running       | 自检/定位/拉起目标应用等前置     |
 * | OPENING_APP     | running       | 正在打开目标应用               |
 * | RUNNING         | running       | 正在跑                       |
 * | CHECKPOINT      | running       | 到达目标点，正在点位核验         |
 * | SUBMITTING      | running       | 正在提交                     |
 * | DONE            | finished      | 正常完成                     |
 * | ABORTED         | finished      | 人工/自动急停                |
 * | FAILED          | failed        | 失败（带原因）               |
 */
enum class JobPhase {
    /** 空闲：没有任务在跑。 */
    IDLE,

    /** 准备中：Root 自检、定位校验、拉起目标应用等前置工作。 */
    PREPARING,

    /** 正在打开目标应用（面板搜索 / 搜索结果点击）。 */
    OPENING_APP,

    /** 已进入跑步页，正在跑（含中途点位核验之外的巡航）。 */
    RUNNING,

    /** 到达目标点，正在执行点位核验（人脸核验）。 */
    CHECKPOINT,

    /** 里程已达成目标，正在执行提交链路（提交成绩 → 弹窗 → 终点人脸）。 */
    SUBMITTING,

    /** 正常完成（已提交或按要求停在安全位置）。 */
    DONE,

    /** 已急停（位置冻结保持，mock 未拆）。 */
    ABORTED,

    /** 失败（电量不足、定位偏离、元素找不到等）。 */
    FAILED;

    companion object {
        /** 从持久化字符串还原。未知值一律当 IDLE，绝不抛异常。 */
        fun fromName(value: String?): JobPhase = when (value) {
            IDLE.name -> IDLE
            PREPARING.name -> PREPARING
            OPENING_APP.name -> OPENING_APP
            RUNNING.name -> RUNNING
            CHECKPOINT.name -> CHECKPOINT
            SUBMITTING.name -> SUBMITTING
            DONE.name -> DONE
            ABORTED.name -> ABORTED
            FAILED.name -> FAILED
            else -> IDLE
        }
    }

    /** 是否已到终态（终态之后不应再被推进）。 */
    val isFinal: Boolean
        get() = this == DONE || this == ABORTED || this == FAILED

    /** 是否属于「任务在途」。 */
    val isActive: Boolean
        get() = this == PREPARING || this == OPENING_APP ||
            this == RUNNING || this == CHECKPOINT || this == SUBMITTING
}
