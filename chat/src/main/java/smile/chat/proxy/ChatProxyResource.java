/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.chat.proxy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.mutiny.Multi;
import io.vertx.ext.web.RoutingContext;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestStreamElementType;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import smile.auth.AuthConfig;
import smile.auth.AuthContext;
import smile.auth.OidcPrincipal;
import smile.auth.User;
import smile.auth.UserService;
import smile.chat.ChatCompletionChunk;
import smile.chat.ChatCompletionObject;
import smile.chat.ChatMessageObject;
import smile.chat.CompletionRequest;
import smile.chat.Conversation;
import smile.chat.ConversationIds;
import smile.chat.ConversationItem;
import smile.chat.ConversationService;
import smile.chat.MediaService;
import smile.chat.MessageContentCodec;
import smile.chat.agent.ChatAgentBridge;
import smile.chat.agent.InternalAgentAuth;
import smile.chat.blob.ClientIdentity;
import smile.llm.AudioUrlPart;
import smile.llm.ChatCompletion;
import smile.llm.ContentPart;
import smile.llm.FinishReason;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.ToolCall;
import smile.llm.VideoUrlPart;

/**
 * Stateful OpenAI-compatible {@code POST /v1/chat/completions} proxy resource in {@code smile-chat}.
 *
 * <p>Handles authentication, resolves internal {@code /api/v1/media/{contentId}} attachments
 * into inline {@code data:<mime>;base64,...} URIs before forwarding to the upstream stateless
 * inference engine, routes eligible OAuth/OIDC turns through the optional server-side
 * {@code kirin} {@link ChatAgentBridge}, streams SSE chunks back to the client with disconnect
 * cancellation, and persists turns in {@link Conversation} / {@link ConversationItem}.
 *
 * @author Haifeng Li
 */
@Path("/v1/chat/completions")
public class ChatProxyResource {
    private static final Logger LOG = Logger.getLogger(ChatProxyResource.class);

    /**
     * Internal HTTP header recognized alongside {@link InternalAgentAuth#HEADER_TOKEN}
     * on loopback calls from a server-side agent plugin.
     */
    public static final String INTERNAL_AGENT_HEADER = InternalAgentAuth.HEADER_INTERNAL_AGENT;

    @Inject
    public RoutingContext routingContext;

    @Inject
    ManagedExecutor executor;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    MediaService mediaService;

    @Inject
    AuthConfig authConfig;

    @Inject
    public AuthContext authContext;

    @Inject
    UserService userService;

    @Inject
    ConversationService conversationService;

    @Inject
    public ChatAgentBridge agentBridge;

    @Inject
    UpstreamInferenceClient upstreamClient;

    @Inject
    UpstreamAuthSupplier upstreamAuthSupplier;

    @ConfigProperty(name = "quarkus.http.port", defaultValue = "8080")
    int configuredHttpPort;

    @ConfigProperty(name = "smile.chat.agent.enabled", defaultValue = "true")
    public boolean agentEnabled = true;

    /**
     * Non-streaming chat completion ({@code stream: false} or omitted).
     *
     * @param headers HTTP request headers.
     * @param request completion request.
     * @return OpenAI {@code chat.completion} JSON response.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Blocking
    public Response completeJson(@Context HttpHeaders headers, CompletionRequest request) {
        validate(request);
        boolean internalHop = isInternalAgentHop(headers);
        if (!internalHop && userService != null) {
            userService.ensureAuthenticatedUser(authContext);
        }
        Conversation conversation = internalHop ? null : newConversation(headers, request);
        Long callerUserId = authContext != null ? authContext.userId() : null;
        String callerIp = ClientIdentity.resolveClientIp(
                routingContext, headers, authConfig != null && authConfig.trustForwardedHeaders());

        if (shouldRouteToKirinAgent(headers, request)) {
            User oauthUser = authContext.user();
            int localPort = resolveLocalPort();
            String id = newCompletionId();
            long created = Instant.now().getEpochSecond();
            String modelName = request.model != null && !request.model.isBlank() ? request.model : "default";
            ChatAgentBridge.AgentTurnContext turnContext = buildTurnContext(request, authContext, oauthUser);
            ChatCompletion completion = agentBridge.complete(
                    oauthUser, request, localPort, modelName, turnContext, null, null);
            if (completion != null && !internalHop) {
                if (conversation != null) {
                    conversation.agentMode = true;
                }
                saveConversation(conversation, callerUserId, callerIp, request,
                        formatAssistantContent(completion), request.model, true);
            }
            return Response.ok(ChatCompletionObject.of(id, created, modelName, completion))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        Message[] resolvedMessages = resolveMediaForUpstream(request.messages, callerUserId, callerIp);
        byte[] payload = encodeUpstreamPayload(request, resolvedMessages, false);
        String sessionId = resolveSessionId(request, headers);
        Map<String, String> extraHeaders = upstreamAuthSupplier.headers(
                new UpstreamRequestContext("POST", "/v1/chat/completions", sessionId, authContext, headers));

        HttpResponse<byte[]> upstream = upstreamClient.forward(
                "POST",
                "/v1/chat/completions",
                payload,
                MediaType.APPLICATION_JSON,
                MediaType.APPLICATION_JSON,
                extraHeaders);

        if (upstream.statusCode() < 200 || upstream.statusCode() >= 300) {
            return UpstreamInferenceClient.toJaxRsResponse(upstream);
        }

        if (!internalHop && upstream.body() != null && upstream.body().length > 0) {
            try {
                JsonNode root = objectMapper.readTree(upstream.body());
                String assistantStored = extractAssistantStoredContent(root);
                String responseModel = root.path("model").asString(request.model);
                saveConversation(conversation, callerUserId, callerIp, request,
                        assistantStored, responseModel, false);
            } catch (Exception e) {
                LOG.warn("Failed to parse or persist upstream chat completion response", e);
            }
        }
        return UpstreamInferenceClient.toJaxRsResponse(upstream);
    }

    /**
     * Streaming chat completion ({@code stream: true}).
     *
     * @param headers HTTP request headers.
     * @param request completion request.
     * @return SSE stream of JSON chunk payloads plus a final {@code [DONE]}.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.SERVER_SENT_EVENTS)
    @RestStreamElementType(MediaType.TEXT_PLAIN)
    public Multi<String> completeStream(@Context HttpHeaders headers, CompletionRequest request) {
        validate(request);
        boolean internalHop = isInternalAgentHop(headers);
        User initialUser = authContext != null ? authContext.user() : null;
        OidcPrincipal pendingPrincipal = (!internalHop && initialUser == null
                && authContext != null && authContext.isOidcAuthenticated())
                ? authContext.oidcPrincipal()
                : null;
        boolean useKirin = shouldRouteToKirinAgent(headers, request);
        String callerIp = ClientIdentity.resolveClientIp(
                routingContext, headers, authConfig != null && authConfig.trustForwardedHeaders());
        String userAgent = headers != null ? headers.getHeaderString("User-Agent") : null;
        int localPort = useKirin ? resolveLocalPort() : configuredHttpPort;
        String modelName = request.model != null && !request.model.isBlank() ? request.model : "default";

        if (useKirin && (initialUser != null || pendingPrincipal != null)) {
            ChatAgentBridge.AgentTurnContext turnContext = buildTurnContext(request, authContext, initialUser);
            return streamKirinAgent(
                    initialUser, pendingPrincipal, turnContext, callerIp, userAgent,
                    request, newCompletionId(), Instant.now().getEpochSecond(), modelName, localPort);
        }

        // Capture upstream auth headers on request thread (AuthContext is request-scoped).
        String sessionId = resolveSessionId(request, headers);
        Map<String, String> capturedHeaders = upstreamAuthSupplier.headers(
                new UpstreamRequestContext("POST", "/v1/chat/completions", sessionId, authContext, headers));

        return Multi.createFrom().emitter(emitter -> {
            AtomicReference<CompletableFuture<HttpResponse<InputStream>>> futureRef = new AtomicReference<>();
            AtomicReference<InputStream> streamRef = new AtomicReference<>();
            emitter.onTermination(() -> {
                CompletableFuture<HttpResponse<InputStream>> f = futureRef.getAndSet(null);
                if (f != null && !f.isDone()) {
                    f.cancel(true);
                }
                InputStream in = streamRef.getAndSet(null);
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
            });

            executor.supplyAsync(() -> {
                try {
                    User resolvedUser = initialUser;
                    if (pendingPrincipal != null && userService != null) {
                        resolvedUser = userService.ensureOidcUser(pendingPrincipal);
                    }
                    Long callerUserId = resolvedUser != null ? resolvedUser.id : null;
                    Conversation conversation = internalHop
                            ? null
                            : newConversation(callerIp, userAgent, callerUserId, request.model, false);

                    Message[] resolvedMessages = resolveMediaForUpstream(request.messages, callerUserId, callerIp);
                    byte[] payload = encodeUpstreamPayload(request, resolvedMessages, true);
                    CompletableFuture<HttpResponse<InputStream>> future = upstreamClient.forwardStreamAsync(
                            "POST",
                            "/v1/chat/completions",
                            payload,
                            MediaType.APPLICATION_JSON,
                            MediaType.SERVER_SENT_EVENTS,
                            capturedHeaders);
                    futureRef.set(future);
                    if (emitter.isCancelled()) {
                        future.cancel(true);
                        return null;
                    }
                    HttpResponse<InputStream> upstream;
                    try {
                        upstream = future.join();
                    } catch (CompletionException ce) {
                        Throwable cause = ce.getCause() != null ? ce.getCause() : ce;
                        if (cause instanceof IOException io) {
                            throw new jakarta.ws.rs.ServiceUnavailableException(
                                    "Upstream inference engine unavailable: " + io.getMessage());
                        }
                        throw cause;
                    }

                    InputStream bodyStream = upstream.body();
                    streamRef.set(bodyStream);
                    if (emitter.isCancelled()) {
                        try {
                            bodyStream.close();
                        } catch (IOException ignored) {
                        }
                        return null;
                    }

                    if (upstream.statusCode() < 200 || upstream.statusCode() >= 300) {
                        byte[] errBytes;
                        try (InputStream in = bodyStream) {
                            errBytes = in.readAllBytes();
                        }
                        String respType = upstream.headers()
                                .firstValue(HttpHeaders.CONTENT_TYPE)
                                .orElse(MediaType.APPLICATION_JSON);
                        Response errResp = Response.status(upstream.statusCode())
                                .type(respType)
                                .entity(errBytes)
                                .build();
                        if (!emitter.isCancelled()) {
                            emitter.fail(new WebApplicationException(errResp));
                        }
                        return null;
                    }

                    StringBuilder reasoningAcc = new StringBuilder();
                    StringBuilder contentAcc = new StringBuilder();
                    Map<Integer, ToolCallAccumulator> toolAcc = new LinkedHashMap<>();
                    String observedModel = request.model;

                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (emitter.isCancelled()) {
                                break;
                            }
                            if (!line.startsWith("data:")) {
                                continue;
                            }
                            String data = line.substring(5).trim();
                            if (data.isEmpty()) {
                                continue;
                            }
                            if ("[DONE]".equals(data)) {
                                break;
                            }
                            observedModel = accumulateStreamChunk(data, reasoningAcc, contentAcc, toolAcc, observedModel);
                            emitter.emit(data);
                        }
                    }

                    if (!emitter.isCancelled()) {
                        if (!internalHop) {
                            String assistantStored = buildStoredFromAccumulated(reasoningAcc, contentAcc, toolAcc);
                            saveConversation(conversation, callerUserId, callerIp, request,
                                    assistantStored, observedModel, false);
                        }
                        emitter.emit("[DONE]");
                        emitter.complete();
                    }
                    return null;
                } catch (Throwable t) {
                    if (!emitter.isCancelled()) {
                        emitter.fail(t);
                    }
                    return null;
                } finally {
                    futureRef.set(null);
                    streamRef.set(null);
                }
            });
        });
    }

    private Multi<String> streamKirinAgent(
            User initialUser,
            OidcPrincipal pendingPrincipal,
            ChatAgentBridge.AgentTurnContext initialTurnContext,
            String callerIp,
            String userAgent,
            CompletionRequest request,
            String id,
            long created,
            String modelName,
            int localPort
    ) {
        return Multi.createFrom().emitter(emitter -> {
            AtomicBoolean isFirst = new AtomicBoolean(true);
            AtomicReference<Future<?>> taskRef = new AtomicReference<>();
            emitter.onTermination(() -> {
                Future<?> task = taskRef.getAndSet(null);
                if (task != null && !task.isDone()) {
                    task.cancel(true);
                }
            });

            Future<?> submitted = executor.submit(() -> {
                try {
                    User oauthUser = initialUser;
                    if (oauthUser == null && pendingPrincipal != null && userService != null) {
                        oauthUser = userService.ensureOidcUser(pendingPrincipal);
                    }
                    Long callerUserId = oauthUser != null ? oauthUser.id : null;
                    Conversation conversation = newConversation(
                            callerIp, userAgent, callerUserId, request.model, true);
                    ChatAgentBridge.AgentTurnContext effectiveContext = enrichTurnContext(
                            initialTurnContext, oauthUser);
                    ChatCompletion completion = agentBridge.complete(
                            oauthUser,
                            request,
                            localPort,
                            modelName,
                            effectiveContext,
                            chunk -> {
                                if (emitter.isCancelled() || chunk == null || chunk.isEmpty()) {
                                    return;
                                }
                                boolean first = isFirst.compareAndSet(true, false);
                                var delta = first
                                        ? new ChatCompletionChunk.Delta("assistant", chunk)
                                        : new ChatCompletionChunk.Delta(null, chunk);
                                var choice = new ChatCompletionChunk.Choice(0, delta, null, null);
                                var event = new ChatCompletionChunk(
                                        id, "chat.completion.chunk", created, modelName, List.of(choice));
                                emitter.emit(toJson(event));
                            },
                            status -> {
                                if (emitter.isCancelled() || status == null || status.isBlank()) {
                                    return;
                                }
                                var delta = ChatCompletionChunk.Delta.status(status.trim());
                                var choice = new ChatCompletionChunk.Choice(0, delta, null, null);
                                var event = new ChatCompletionChunk(
                                        id, "chat.completion.chunk", created, modelName, List.of(choice));
                                emitter.emit(toJson(event));
                            }
                    );
                    if (completion != null && !emitter.isCancelled()) {
                        saveConversation(conversation, callerUserId, callerIp, request,
                                formatAssistantContent(completion), request.model, true);
                    }
                    if (!emitter.isCancelled()) {
                        FinishReason reason = completion != null && completion.reason() != null
                                ? completion.reason()
                                : FinishReason.stop;
                        var delta = new ChatCompletionChunk.Delta(null, null);
                        var choice = new ChatCompletionChunk.Choice(0, delta, null, reason);
                        var event = new ChatCompletionChunk(
                                id, "chat.completion.chunk", created, modelName, List.of(choice));
                        emitter.emit(toJson(event));
                        if (request.includeUsage()) {
                            emitter.emit(toJson(ChatCompletionChunk.usage(
                                    id, created, modelName, ChatCompletionObject.usageOf(completion))));
                        }
                        emitter.emit("[DONE]");
                        emitter.complete();
                    }
                } catch (Throwable t) {
                    if (!emitter.isCancelled()) {
                        emitter.fail(t);
                    }
                } finally {
                    taskRef.set(null);
                }
            });
            taskRef.set(submitted);
            if (emitter.isCancelled()) {
                submitted.cancel(true);
            }
        });
    }

    /**
     * Returns {@code true} when the request is a verified internal loopback LLM call
     * from {@code KirinAgentBridge} carrying the per-process cryptographic secret.
     */
    public boolean isInternalAgentHop(HttpHeaders headers) {
        if (headers == null) {
            return false;
        }
        return InternalAgentAuth.isValidInternalHop(
                routingContext,
                headers.getHeaderString(InternalAgentAuth.HEADER_TOKEN),
                headers.getHeaderString(INTERNAL_AGENT_HEADER));
    }

    /**
     * Evaluates the strict OAuth activation gate ({@code REQ-KIRIN-03}).
     */
    public boolean shouldRouteToKirinAgent(HttpHeaders headers, CompletionRequest request) {
        if (!agentEnabled) {
            return false;
        }
        if (authContext == null || !authContext.isOAuthUser()) {
            return false;
        }
        if (isInternalAgentHop(headers)) {
            return false;
        }
        if (agentBridge == null || !agentBridge.isAvailable()) {
            return false;
        }
        try {
            if (request.toChatOptions().hasTools()) {
                return false;
            }
        } catch (IllegalArgumentException ignored) {
            return false;
        }
        if (request.messages != null) {
            for (var m : request.messages) {
                if (m != null && m.hasMedia()) {
                    return false;
                }
            }
        }
        return true;
    }

    private Message[] resolveMediaForUpstream(Message[] messages, Long callerUserId, String callerIp) {
        if (messages == null || mediaService == null) {
            return messages;
        }
        return mediaService.resolveInternalMedia(messages, callerUserId, callerIp);
    }

    /**
     * Serializes a {@link CompletionRequest} with resolved inline media URLs into
     * standard OpenAI Chat Completions JSON for upstream engines (omitting the
     * internal {@code conversation} field).
     */
    byte[] encodeUpstreamPayload(CompletionRequest request, Message[] messages, boolean stream) {
        ObjectNode root = objectMapper.createObjectNode();
        if (request.model != null && !request.model.isBlank()) {
            root.put("model", request.model);
        }
        ArrayNode msgArray = root.putArray("messages");
        if (messages != null) {
            for (Message m : messages) {
                msgArray.add(encodeMessage(m));
            }
        }
        root.put("stream", stream);
        if (request.streamOptions != null && request.streamOptions.includeUsage != null) {
            ObjectNode opts = root.putObject("stream_options");
            opts.put("include_usage", request.streamOptions.includeUsage);
        }
        if (request.maxTokens != null) {
            root.put("max_tokens", request.maxTokens);
        }
        if (request.maxCompletionTokens != null) {
            root.put("max_completion_tokens", request.maxCompletionTokens);
        }
        if (request.temperature != null) {
            root.put("temperature", request.temperature);
        }
        if (request.topP != null) {
            root.put("top_p", request.topP);
        }
        if (request.logprobs) {
            root.put("logprobs", true);
        }
        if (request.seed != 0) {
            root.put("seed", request.seed);
        }
        if (request.tools != null && !request.tools.isNull()) {
            root.set("tools", request.tools);
        }
        if (request.toolChoice != null && !request.toolChoice.isNull()) {
            root.set("tool_choice", request.toolChoice);
        }
        if (request.parallelToolCalls != null) {
            root.put("parallel_tool_calls", request.parallelToolCalls);
        }
        if (request.thinking != null && !request.thinking.isNull()) {
            root.set("thinking", request.thinking);
        }
        if (request.chatTemplateKwargs != null && !request.chatTemplateKwargs.isNull()) {
            root.set("chat_template_kwargs", request.chatTemplateKwargs);
        }
        if (request.reasoningEffort != null && !request.reasoningEffort.isBlank()) {
            root.put("reasoning_effort", request.reasoningEffort);
        }
        if (request.preserveThinking != null) {
            root.put("preserve_thinking", request.preserveThinking);
        }
        try {
            return objectMapper.writeValueAsBytes(root);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to serialize upstream chat request", e);
        }
    }

    private ObjectNode encodeMessage(Message m) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("role", m.role().name());
        if (m.hasMedia()) {
            ArrayNode parts = node.putArray("content");
            for (ContentPart part : m.parts()) {
                if (part instanceof TextPart text) {
                    ObjectNode p = parts.addObject();
                    p.put("type", "text");
                    p.put("text", text.text());
                } else if (part instanceof ImageUrlPart img) {
                    ObjectNode p = parts.addObject();
                    p.put("type", "image_url");
                    p.putObject("image_url").put("url", img.url());
                } else if (part instanceof VideoUrlPart vid) {
                    ObjectNode p = parts.addObject();
                    p.put("type", "video_url");
                    ObjectNode v = p.putObject("video_url");
                    v.put("url", vid.url());
                    if (vid.fps() != null) {
                        v.put("fps", vid.fps());
                    }
                } else if (part instanceof AudioUrlPart aud) {
                    ObjectNode p = parts.addObject();
                    p.put("type", "audio_url");
                    p.putObject("audio_url").put("url", aud.url());
                }
            }
        } else {
            String text = m.content();
            if (m.hasToolCalls() && (text == null || text.isEmpty())) {
                node.putNull("content");
            } else {
                node.put("content", text != null ? text : "");
            }
        }
        if (m.hasToolCalls()) {
            ArrayNode calls = node.putArray("tool_calls");
            for (ToolCall tc : m.toolCalls()) {
                ObjectNode tcNode = calls.addObject();
                tcNode.put("id", tc.id());
                tcNode.put("type", tc.type() != null ? tc.type() : "function");
                ObjectNode fn = tcNode.putObject("function");
                fn.put("name", tc.function().name());
                fn.put("arguments", tc.function().arguments() != null ? tc.function().arguments() : "{}");
            }
        }
        if (m.toolCallId() != null) {
            node.put("tool_call_id", m.toolCallId());
        }
        if (m.name() != null) {
            node.put("name", m.name());
        }
        if (m.reasoning() != null) {
            node.put("reasoning_content", m.reasoning());
        }
        return node;
    }

    private String accumulateStreamChunk(
            String data,
            StringBuilder reasoningAcc,
            StringBuilder contentAcc,
            Map<Integer, ToolCallAccumulator> toolAcc,
            String currentModel
    ) {
        try {
            JsonNode chunk = objectMapper.readTree(data);
            String m = chunk.path("model").asString(null);
            if (m != null && !m.isBlank()) {
                currentModel = m;
            }
            JsonNode choices = chunk.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return currentModel;
            }
            JsonNode delta = choices.get(0).path("delta");
            if (delta.has("reasoning_content") && delta.get("reasoning_content").isString()) {
                reasoningAcc.append(delta.get("reasoning_content").asString());
            } else if (delta.has("reasoning") && delta.get("reasoning").isString()) {
                reasoningAcc.append(delta.get("reasoning").asString());
            }
            if (delta.has("content") && delta.get("content").isString()) {
                contentAcc.append(delta.get("content").asString());
            }
            JsonNode toolCalls = delta.path("tool_calls");
            if (toolCalls.isArray()) {
                for (JsonNode tc : toolCalls) {
                    int idx = tc.path("index").asInt(0);
                    ToolCallAccumulator acc = toolAcc.computeIfAbsent(idx, k -> new ToolCallAccumulator());
                    if (tc.has("id") && tc.get("id").isString()) {
                        acc.id = tc.get("id").asString();
                    }
                    if (tc.has("type") && tc.get("type").isString()) {
                        acc.type = tc.get("type").asString();
                    }
                    JsonNode fn = tc.path("function");
                    if (fn.has("name") && fn.get("name").isString()) {
                        acc.name.append(fn.get("name").asString());
                    }
                    if (fn.has("arguments") && fn.get("arguments").isString()) {
                        acc.arguments.append(fn.get("arguments").asString());
                    }
                }
            }
        } catch (Exception ignored) {
            // Non-standard SSE chunk; still passed through to client.
        }
        return currentModel;
    }

    private String buildStoredFromAccumulated(
            StringBuilder reasoningAcc,
            StringBuilder contentAcc,
            Map<Integer, ToolCallAccumulator> toolAcc
    ) {
        String combined = combineReasoningAndContent(reasoningAcc.toString(), contentAcc.toString());
        if (toolAcc.isEmpty()) {
            return combined;
        }
        ObjectNode msg = objectMapper.createObjectNode();
        msg.put("role", "assistant");
        if (!combined.isEmpty()) {
            msg.put("content", combined);
        }
        ArrayNode calls = msg.putArray("tool_calls");
        for (ToolCallAccumulator acc : toolAcc.values()) {
            ObjectNode tc = calls.addObject();
            tc.put("id", acc.id != null ? acc.id : "");
            tc.put("type", acc.type != null ? acc.type : "function");
            ObjectNode fn = tc.putObject("function");
            fn.put("name", acc.name.toString());
            fn.put("arguments", acc.arguments.toString());
        }
        try {
            return objectMapper.writeValueAsString(msg);
        } catch (JacksonException e) {
            return combined;
        }
    }

    private String extractAssistantStoredContent(JsonNode root) {
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return "";
        }
        JsonNode message = choices.get(0).path("message");
        if (message.has("tool_calls") && message.get("tool_calls").isArray()
                && !message.get("tool_calls").isEmpty()) {
            try {
                return objectMapper.writeValueAsString(message);
            } catch (JacksonException e) {
                return message.path("content").asString("");
            }
        }
        String reasoning = message.has("reasoning_content") && message.get("reasoning_content").isString()
                ? message.get("reasoning_content").asString()
                : (message.has("reasoning") && message.get("reasoning").isString()
                        ? message.get("reasoning").asString()
                        : "");
        String content = message.path("content").asString("");
        return combineReasoningAndContent(reasoning, content);
    }

    private static String combineReasoningAndContent(String reasoning, String content) {
        String r = reasoning != null ? reasoning : "";
        String c = content != null ? content : "";
        if (r.isEmpty()) {
            return c;
        }
        return "<think>" + r + "</think>" + c;
    }

    private String formatAssistantContent(ChatCompletion completion) {
        if (completion == null) {
            return "";
        }
        if (completion.hasToolCalls()) {
            try {
                return objectMapper.writeValueAsString(ChatMessageObject.of(completion));
            } catch (JacksonException e) {
                return completion.content() != null ? completion.content() : "";
            }
        }
        return completion.content() != null ? completion.content() : "";
    }

    private void validate(CompletionRequest request) {
        if (request == null || request.messages == null || request.messages.length == 0) {
            throw new BadRequestException("messages must not be empty");
        }
        for (var message : request.messages) {
            if (message == null) {
                throw new BadRequestException("messages must not contain null entries");
            }
            if (message.hasAudio()) {
                throw new BadRequestException("Audio input is not supported by this model");
            }
        }
        try {
            request.toChatOptions();
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }
    }

    private int resolveLocalPort() {
        try {
            if (routingContext != null && routingContext.request() != null
                    && routingContext.request().localAddress() != null) {
                int port = routingContext.request().localAddress().port();
                if (port > 0) {
                    return port;
                }
            }
        } catch (Exception ignored) {
        }
        return configuredHttpPort > 0 ? configuredHttpPort : 8080;
    }

    private Conversation newConversation(HttpHeaders headers, CompletionRequest request) {
        Conversation conversation = new Conversation();
        conversation.setContext(routingContext, headers,
                authConfig != null && authConfig.trustForwardedHeaders());
        if (authContext != null && authContext.isLoggedIn()) {
            conversation.userId = authContext.userId();
        }
        if (request != null && request.model != null && !request.model.isBlank()) {
            conversation.modelId = request.model.trim();
        }
        return conversation;
    }

    private static Conversation newConversation(
            String clientIp, String userAgent, Long userId, String modelId, boolean agentMode) {
        Conversation conversation = new Conversation();
        conversation.clientIP = clientIp;
        conversation.userAgent = userAgent;
        conversation.userId = userId;
        if (modelId != null && !modelId.isBlank()) {
            conversation.modelId = modelId.trim();
        }
        conversation.agentMode = agentMode;
        return conversation;
    }

    private static String newCompletionId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * Persists the user message and assistant reply for this turn.
     */
    @Transactional
    public void saveConversation(
            Conversation scratch,
            Long callerUserId,
            String clientIp,
            CompletionRequest request,
            String assistantContent,
            String modelId,
            boolean agentMode
    ) {
        Long conversationId = ConversationIds.parseOptional(request.conversation);
        Conversation conversation;
        if (conversationId != null) {
            conversation = Conversation.findById(conversationId);
            if (conversation == null) {
                throw new NotFoundException("Conversation not found: " + request.conversation);
            }
            conversationService.ensureAccess(conversation, callerUserId, clientIp);
            if (modelId != null && !modelId.isBlank()) {
                conversation.modelId = modelId.trim();
            }
            if (agentMode) {
                conversation.agentMode = true;
            }
        } else {
            if (modelId != null && !modelId.isBlank()) {
                scratch.modelId = modelId.trim();
            }
            scratch.agentMode = agentMode;
            scratch.persist();
            ConversationService.ensureDefaultTitle(scratch);
            conversation = scratch;
            conversationId = conversation.id;
        }

        String userMessageText = null;
        for (int i = request.messages.length; i-- > 0;) {
            var message = request.messages[i];
            if (message.role() == Role.user) {
                userMessageText = MessageContentCodec.toStoredContent(message);
                ConversationItem item = new ConversationItem();
                item.conversationId = conversationId;
                item.role = message.role().toString();
                item.content = userMessageText;
                item.persist();
                mediaService.linkToMessage(
                        conversationId, item.id, MessageContentCodec.mediaContentIds(message));
                break;
            }
        }

        if (assistantContent != null) {
            ConversationItem item = new ConversationItem();
            item.conversationId = conversationId;
            item.role = Role.assistant.toString();
            item.content = assistantContent;
            if (modelId != null && !modelId.isBlank()) {
                item.modelId = modelId.trim();
            }
            item.agentMode = agentMode;
            item.persist();
        }

        if (userMessageText != null) {
            conversationService.touchAfterMessage(conversation, userMessageText);
        }
    }

    /**
     * Builds an immutable {@link ChatAgentBridge.AgentTurnContext} from the incoming
     * request and caller authentication context.
     */
    public static ChatAgentBridge.AgentTurnContext buildTurnContext(
            CompletionRequest request, AuthContext authContext, User resolvedUser) {
        String convId = (request != null && request.conversation != null && !request.conversation.isBlank())
                ? request.conversation.trim()
                : null;
        OidcPrincipal principal = authContext != null ? authContext.oidcPrincipal() : null;
        String subject = principal != null && principal.subject() != null && !principal.subject().isBlank()
                ? principal.subject()
                : (resolvedUser != null ? resolvedUser.externalId : null);
        String email = principal != null && principal.email() != null && !principal.email().isBlank()
                ? principal.email()
                : (resolvedUser != null ? resolvedUser.email : null);
        Set<String> roles = principal != null ? principal.roles() : Set.of();
        return new ChatAgentBridge.AgentTurnContext(convId, subject, email, roles);
    }

    private static ChatAgentBridge.AgentTurnContext enrichTurnContext(
            ChatAgentBridge.AgentTurnContext base, User resolvedUser) {
        if (base == null) {
            return new ChatAgentBridge.AgentTurnContext(
                    null,
                    resolvedUser != null ? resolvedUser.externalId : null,
                    resolvedUser != null ? resolvedUser.email : null,
                    Set.of());
        }
        if ((base.subject() != null && base.email() != null) || resolvedUser == null) {
            return base;
        }
        return new ChatAgentBridge.AgentTurnContext(
                base.conversationId(),
                base.subject() != null ? base.subject() : resolvedUser.externalId,
                base.email() != null ? base.email() : resolvedUser.email,
                base.roles());
    }

    private static String resolveSessionId(CompletionRequest request, HttpHeaders headers) {
        if (request != null && request.conversation != null && !request.conversation.isBlank()) {
            return request.conversation.trim();
        }
        if (headers != null) {
            String headerSession = headers.getHeaderString("x-session-id");
            if (headerSession != null && !headerSession.isBlank()) {
                return headerSession.trim();
            }
        }
        return null;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new RuntimeException("Failed to serialize SSE chunk", e);
        }
    }

    private static final class ToolCallAccumulator {
        String id;
        String type;
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }
}
