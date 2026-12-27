package com.ycr.framework.data.permission.exception;

/**
 * 数据权限校验或范围解析失败异常：遇到解析失败、歧义操作或系统故障时 fail-closed 且 fail-loud，中止查询。
 *
 * @author ycr
 */
public class DataPermissionException extends RuntimeException {

    public DataPermissionException(String message) {
        super(message);
    }

    public DataPermissionException(String message, Throwable cause) {
        super(message, cause);
    }
}
