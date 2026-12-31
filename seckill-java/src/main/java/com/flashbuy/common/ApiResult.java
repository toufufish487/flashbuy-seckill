package com.flashbuy.common;

/**
 * 统一响应体。所有接口都返回该结构，避免前端对不同接口写不同解析分支。
 */
public class ApiResult<T> {

    private int code;
    private String msg;
    private T data;

    public ApiResult() {
    }

    public ApiResult(int code, String msg, T data) {
        this.code = code;
        this.msg = msg;
        this.data = data;
    }

    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<>(ResultCode.SUCCESS.getCode(), ResultCode.SUCCESS.getMsg(), data);
    }

    public static <T> ApiResult<T> fail(ResultCode rc) {
        return new ApiResult<>(rc.getCode(), rc.getMsg(), null);
    }

    public static <T> ApiResult<T> fail(ResultCode rc, String msg) {
        return new ApiResult<>(rc.getCode(), msg, null);
    }

    public int getCode() {
        return code;
    }

    public void setCode(int code) {
        this.code = code;
    }

    public String getMsg() {
        return msg;
    }

    public void setMsg(String msg) {
        this.msg = msg;
    }

    public T getData() {
        return data;
    }

    public void setData(T data) {
        this.data = data;
    }
}
