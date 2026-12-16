package com.security.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class ApplicationTests {

	@MockitoBean
	private org.springframework.ai.vectorstore.VectorStore vectorStore;

	@MockitoBean
	private io.nats.client.Connection natsConnection;

	@Test
	void contextLoads() {
	}

}
