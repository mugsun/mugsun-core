package com.mugsun.core.tx.outbox;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** 物理持有者与 CAS 条件。无令牌的旧 API 只能更新由旧 API 认领的行。 */
record OutboxClaim(String owner, String token, boolean legacy) {

	static OutboxClaim create(OutboxSchema schema, String worker, String token) {
		if (token == null || token.isBlank() || token.length() > 64 || token.startsWith("v1:")) {
			throw new IllegalArgumentException("Invalid outbox claim token");
		}
		return schema.claimToken() ? new OutboxClaim(boundedWorker(worker), token, false)
			: new OutboxClaim("v2:" + digest(worker).substring(0, 24) + ":" + digest(token).substring(0, 32), null, false);
	}

	static OutboxClaim legacy(OutboxSchema schema, String worker) {
		String nonce = UUID.randomUUID().toString().replace("-", "");
		return schema.claimToken() ? new OutboxClaim(boundedWorker(worker), "v1:" + nonce, true)
			: new OutboxClaim(legacyPrefix(worker) + nonce, null, true);
	}

	private static String legacyPrefix(String worker) {
		return "v1:" + digest(worker).substring(0, 24) + ":";
	}

	private static String boundedWorker(String worker) {
		return worker.length() <= 64 ? worker : digest(worker);
	}

	private static String digest(String text) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
				.digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	/** 旧签名无法传入随机数，仅对旧认领按工作进程匹配。读取及隔离时始终精确匹配。 */
	String predicate(List<Object> args, boolean exact) {
		if (legacy && !exact && token == null) {
			args.add(owner.substring(0, owner.lastIndexOf(':') + 1) + "%");
			return " AND locked_by LIKE ?";
		}
		args.add(owner);
		if (token == null) {
			return " AND locked_by = ?";
		}
		if (legacy && !exact) {
			return " AND locked_by = ? AND (claim_token IS NULL OR claim_token LIKE 'v1:%')";
		}
		args.add(token);
		return " AND locked_by = ? AND claim_token = ?";
	}
}
