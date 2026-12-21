package com.ycr.framework.rpc.error;

import com.ycr.framework.core.exception.BizException;

/**
 * 下游 RPC 返回 4xx 统一业务错误时抛出的远程业务异常，保留下游 HTTP 状态码与业务码。
 *
 * @author ycr
 */
public class RpcRemoteException extends BizException {

    public RpcRemoteException(int httpStatus, String code, String message) {
        super(httpStatus, code, message);
    }
}
