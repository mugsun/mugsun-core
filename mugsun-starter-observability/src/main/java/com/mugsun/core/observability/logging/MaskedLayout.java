package com.mugsun.core.observability.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Context;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.LayoutBase;

/**
 * 包装在原始 Logback {@link Layout} 之外：整行排版（含异常堆栈、结构化 JSON 输出）完成后统一经
 * {@link LogSecrets#mask} 脱敏再写出，与日志格式解耦。
 */
final class MaskedLayout extends LayoutBase<ILoggingEvent> {

	private final Layout<ILoggingEvent> delegate;

	MaskedLayout(Layout<ILoggingEvent> delegate) {
		this.delegate = delegate;
	}

	@Override
	public String doLayout(ILoggingEvent event) {
		return LogSecrets.mask(delegate.doLayout(event));
	}

	@Override
	public String getFileHeader() {
		return delegate.getFileHeader();
	}

	@Override
	public String getPresentationHeader() {
		return delegate.getPresentationHeader();
	}

	@Override
	public String getPresentationFooter() {
		return delegate.getPresentationFooter();
	}

	@Override
	public String getFileFooter() {
		return delegate.getFileFooter();
	}

	@Override
	public String getContentType() {
		return delegate.getContentType();
	}

	@Override
	public Context getContext() {
		return delegate.getContext();
	}

	@Override
	public void start() {
		delegate.start();
	}

	@Override
	public void stop() {
		delegate.stop();
	}

	@Override
	public boolean isStarted() {
		return delegate.isStarted();
	}
}
