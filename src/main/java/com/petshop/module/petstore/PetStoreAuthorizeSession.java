package com.petshop.module.petstore;

/**
 * 一次「去授权」（门店授权）的会话——单店系统里的临时状态，不落库。
 *
 * <p>为什么要有它：浏览器授权页的 302 回调会打到本机 127.0.0.1 上的临时监听端口。那个请求带着授权码回来时，
 * 单店系统已经不在原来的页面请求里了，只能靠这个会话把「授权码」和「是哪个管理员发起的」对上：
 * 回调处理时用同一个 token 校验（state），拿到码后兑换凭证，结果留给页面轮询读取。</p>
 *
 * <p>状态机：{@code WAITING}（等授权页回调 / 等粘贴授权码）→ {@code EXCHANGING}（回调已拿到码，正在兑换）
 * → {@code SUCCESS} / {@code FAILED}；{@code CANCELLED} 由管理员主动取消。除 {@code WAITING} 外都是终态。</p>
 *
 * <p>生命周期：发起时创建；取消、关闭页面（显式）、成功后由下一次发起覆盖；超过 {@link #TTL_SECONDS} 秒
 * 一律当「超时」处理。**任何状态都不影响收银**——它只是一个旁路的临时对象。</p>
 */
public class PetStoreAuthorizeSession {

    /** 会话有效期（秒）：授权码本身只有 60 秒，会话留一点余量给「粘贴 → 点击兑换」的操作时间 */
    public static final int TTL_SECONDS = 180;
    /** 本地回跳的监听端口数：从 basePort 起最多试这么多个（端口被占时顺延，最多让店员点几次「换一个端口」） */
    public static final int PORT_SCAN = 10;

    public enum Status {
        /** 等授权页把授权码送回来（本地回跳路径），或等管理员粘贴授权码（扫码降级路径） */
        WAITING,
        /** 回调已收到授权码，正在向绒宠社兑换 */
        EXCHANGING,
        /** 兑换成功，凭证已写入本地 */
        SUCCESS,
        /** 兑换失败（码过期 / 被抢先兑换 / 服务不可达），管理员可重新发起 */
        FAILED,
        /** 管理员取消，或发起新的一次授权把它顶掉 */
        CANCELLED
    }

    private final String token;
    private final long operatorId;
    private final long createdAtMillis = System.currentTimeMillis();
    private volatile Status status = Status.WAITING;
    /** 本地回跳地址（含端口）；扫码降级路径为空 */
    private volatile String redirectUri;
    /** 一次性的授权码（只有拿到过才有值；兑换后作废，不留在页面上） */
    private volatile String authorizeCode;
    private volatile String message = "";
    private volatile String storeName = "";

    public PetStoreAuthorizeSession(String token, String redirectUri, long operatorId) {
        this.token = token;
        this.redirectUri = redirectUri;
        this.operatorId = operatorId;
    }

    public String getToken() {
        return token;
    }

    public String getRedirectUri() {
        return redirectUri;
    }

    public void setRedirectUri(String redirectUri) {
        this.redirectUri = redirectUri;
    }

    public long getOperatorId() {
        return operatorId;
    }

    public Status getStatus() {
        return status;
    }

    public String getAuthorizeCode() {
        return authorizeCode;
    }

    public void setAuthorizeCode(String authorizeCode) {
        this.authorizeCode = authorizeCode;
    }

    public String getMessage() {
        return message;
    }

    public String getStoreName() {
        return storeName;
    }

    /** 回调到达：置为「兑换中」并记下授权码；返回 false 表示这个会话已经不能接收授权码了 */
    public synchronized boolean acceptCode(String code) {
        if (status != Status.WAITING) {
            return false;
        }
        this.authorizeCode = code;
        this.status = Status.EXCHANGING;
        return true;
    }

    public synchronized void succeed(String name) {
        this.status = Status.SUCCESS;
        this.storeName = name == null ? "" : name;
        this.message = "已连接 " + (storeName.isEmpty() ? "绒宠社门店" : storeName);
        this.authorizeCode = null; // 用过即丢，不在内存里多留一份一次性凭证
    }

    public synchronized void fail(String reason) {
        this.status = Status.FAILED;
        this.message = reason == null ? "" : reason;
        this.authorizeCode = null;
    }

    public synchronized void cancel() {
        if (status == Status.SUCCESS) {
            return; // 已经成功就不能再被取消，否则页面会把刚成功的凭证显示成「未关联」
        }
        this.status = Status.CANCELLED;
        this.message = "已取消授权";
        this.authorizeCode = null;
    }

    /** 超时：只对「还在等」的会话生效——超时到了仍未拿到授权码，就意味着这次授权没完成 */
    public synchronized void expireIfWaiting(int ttlSeconds) {
        if (status == Status.WAITING && isExpired(ttlSeconds)) {
            this.status = Status.FAILED;
            this.message = "授权超时（" + ttlSeconds / 60 + " 分钟内没有完成授权），可以重新发起";
        }
    }

    public boolean isExpired(int ttlSeconds) {
        return System.currentTimeMillis() - createdAtMillis > ttlSeconds * 1000L;
    }

    public boolean isFinished() {
        return status == Status.SUCCESS || status == Status.FAILED || status == Status.CANCELLED;
    }

}
