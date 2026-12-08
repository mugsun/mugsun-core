package com.mugsun.core.tool.context;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ContextHoldersTest {

	@AfterEach
	void tearDown() {
		UserContextHolder.setProvider(null);
		UserContextHolder.clear();
		TenantContextHolder.setProvider(null);
		TenantContextHolder.clear();
	}

	@Test
	void userContextOverrideTakesPrecedenceAndRestores() {
		UserContext fallback = new UserContext(1L, "alice", "000000", 10L, Set.of("admin"), Set.of("sys:user:list"));
		UserContextHolder.setProvider(() -> Optional.of(fallback));
		assertEquals(1L, UserContextHolder.currentUserId());
		assertTrue(UserContextHolder.current().orElseThrow().hasRole("admin"));
		assertTrue(UserContextHolder.current().orElseThrow().hasPermission("sys:user:list"));

		UserContext nested = UserContext.of(2L, "bob", "t-2");
		String name = UserContextHolder.execute(nested, () -> {
			assertEquals(2L, UserContextHolder.currentUserId());
			assertEquals("bob", UserContextHolder.currentUsername());
			return UserContextHolder.currentUsername();
		});
		assertEquals("bob", name);
		assertEquals(1L, UserContextHolder.currentUserId());
	}

	@Test
	void tenantContextWorksWithFallbackAndCustomProvider() {
		assertTrue(TenantContextHolder.currentTenantId().isEmpty());
		TenantContextHolder.run("t-1", () -> {
			assertEquals(Optional.of("t-1"), TenantContextHolder.currentTenantId());
			TenantContextHolder.run("t-2", () ->
				assertEquals(Optional.of("t-2"), TenantContextHolder.currentTenantId()));
			assertEquals(Optional.of("t-1"), TenantContextHolder.currentTenantId());
		});
		assertTrue(TenantContextHolder.currentTenantId().isEmpty());

		AtomicReference<String> ref = new AtomicReference<>("delegated");
		TenantContextHolder.setProvider(new TenantContextProvider() {
			@Override
			public Optional<String> currentTenantId() {
				return Optional.ofNullable(ref.get());
			}

			@Override
			public <T> T execute(String tenantId, java.util.function.Supplier<T> action) {
				String prev = ref.getAndSet(tenantId);
				try {
					return action.get();
				} finally {
					ref.set(prev);
				}
			}
		});
		assertEquals(Optional.of("delegated"), TenantContextHolder.currentTenantId());
		TenantContextHolder.run("override", () ->
			assertEquals(Optional.of("override"), TenantContextHolder.currentTenantId()));
		assertEquals(Optional.of("delegated"), TenantContextHolder.currentTenantId());
	}
}
