package com.mugsun.core.http;

/**
 * 目标客户端的舱壁满了、这次调用没发出去时抛出的异常。
 * 这次调用没有到达对端（不能算对端失败，也不能重试——重试只会再撞满舱壁），
 * 调用方可以降级、换稍后重试，或按业务拒绝处理。
 */
public class BulkheadFullException extends RuntimeException {

	private final String clientName;

	public BulkheadFullException(String clientName) {
		super("HTTP 客户端「" + clientName + "」的并发上限已满，这次调用没有发出去（mugsun.http.bulkhead）");
		this.clientName = clientName;
	}

	public String clientName() {
		return clientName;
	}
}
