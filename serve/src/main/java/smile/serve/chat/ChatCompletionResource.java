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
package smile.serve.chat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.MediaType;
import io.quarkus.arc.profile.UnlessBuildProfile;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.mutiny.Multi;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.jboss.resteasy.reactive.RestStreamElementType;
import smile.llm.ChatCompletion;
import smile.llm.FinishReason;

/**
 * Pure stateless REST resource exposing the OpenAI-compatible chat completion API
 * at {@code /v1/chat/completions}.
 *
 * <p>When {@code stream} is true, the method returns a {@link Multi} of SSE payloads
 * directly (required for Quarkus SSE framing). When {@code stream} is false or omitted
 * (OpenAI default), a single {@code chat.completion} JSON body is returned.
 * {@link smile.serve.chat.filter.ChatCompletionsAcceptFilter} sets {@code Accept} from the
 * body {@code stream} flag so the correct method is selected even when clients send
 * {@code Accept: application/json}.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@Path("/v1/chat/completions")
public class ChatCompletionResource {

    @Inject
    ChatService service;

    @Inject
    ManagedExecutor executor;

    @Inject
    ObjectMapper objectMapper;

    /**
     * Non-streaming chat completion ({@code stream: false} or omitted).
     *
     * @param request completion request.
     * @return OpenAI {@code chat.completion} JSON object.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Blocking
    public ChatCompletionObject completeJson(CompletionRequest request) {
        validate(request);
        String id = newCompletionId();
        long created = Instant.now().getEpochSecond();
        String modelName = service.modelName();
        ChatCompletion completion = service.complete(request, null);
        return ChatCompletionObject.of(id, created, modelName, completion);
    }

    /**
     * Streaming chat completion ({@code stream: true}).
     *
     * @param request completion request.
     * @return SSE stream of JSON chunk payloads plus a final {@code [DONE]}.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.SERVER_SENT_EVENTS)
    @RestStreamElementType(MediaType.TEXT_PLAIN)
    public Multi<String> completeStream(CompletionRequest request) {
        validate(request);
        String id = newCompletionId();
        long created = Instant.now().getEpochSecond();
        String modelName = service.modelName();

        return Multi.createFrom().emitter(emitter -> {
            AtomicBoolean isFirst = new AtomicBoolean(true);
            boolean toolsRequested;
            try {
                toolsRequested = request.toChatOptions().hasTools();
            } catch (IllegalArgumentException e) {
                toolsRequested = false;
            }
            final boolean suppressContentDeltas = toolsRequested;
            final StreamingReasoningSplitter splitter = service.streamsReasoningFirst(request)
                    ? new StreamingReasoningSplitter(true)
                    : service.repliesMayOpenReasoning() ? StreamingReasoningSplitter.mayOpenReasoning() : null;
            CompletableFuture<ChatCompletion> resultFuture = new CompletableFuture<>();
            SubmissionPublisher<String> publisher =
                    new SubmissionPublisher<>(Runnable::run, Flow.defaultBufferSize());
            AtomicReference<smile.llm.engine.GenerationHandle> handleRef = new AtomicReference<>();

            publisher.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(String chunk) {
                    if (emitter.isCancelled()) {
                        publisher.close();
                        return;
                    }
                    if (suppressContentDeltas) {
                        return;
                    }
                    if (splitter != null) {
                        emitPieces(splitter.push(chunk));
                        return;
                    }
                    boolean first = isFirst.compareAndSet(true, false);
                    var delta = first
                            ? new ChatCompletionChunk.Delta("assistant", chunk)
                            : new ChatCompletionChunk.Delta(null, chunk);
                    var choice = new ChatCompletionChunk.Choice(0, delta, null, null);
                    var event = new ChatCompletionChunk(id, "chat.completion.chunk", created, modelName, List.of(choice));
                    emitter.emit(toJson(event));
                }

                private void emitPieces(List<StreamingReasoningSplitter.Piece> pieces) {
                    for (var piece : pieces) {
                        String role = isFirst.compareAndSet(true, false) ? "assistant" : null;
                        var delta = piece.reasoning()
                                ? ChatCompletionChunk.Delta.reasoning(role, piece.text())
                                : new ChatCompletionChunk.Delta(role, piece.text());
                        var choice = new ChatCompletionChunk.Choice(0, delta, null, null);
                        emitter.emit(toJson(new ChatCompletionChunk(
                                id, "chat.completion.chunk", created, modelName, List.of(choice))));
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    resultFuture.completeExceptionally(throwable);
                    if (!emitter.isCancelled()) {
                        emitter.fail(throwable);
                    }
                }

                @Override
                public void onComplete() {
                    resultFuture.whenComplete((completion, error) -> {
                        if (emitter.isCancelled()) {
                            return;
                        }
                        if (error != null) {
                            emitter.fail(error);
                            return;
                        }
                        if (splitter != null && !suppressContentDeltas) {
                            emitPieces(splitter.finish());
                        }
                        FinishReason reason = completion != null
                                ? completion.reason()
                                : FinishReason.stop;
                        if (completion != null && completion.hasToolCalls()) {
                            boolean firstTool = true;
                            for (var deltas : StreamingToolCallAssembler.replayDeltas(completion)) {
                                String role = firstTool ? "assistant" : null;
                                firstTool = false;
                                var delta = new ChatCompletionChunk.Delta(role, null, deltas);
                                var choice = new ChatCompletionChunk.Choice(0, delta, null, null);
                                var event = new ChatCompletionChunk(
                                        id, "chat.completion.chunk", created, modelName, List.of(choice));
                                emitter.emit(toJson(event));
                            }
                        } else if (suppressContentDeltas && completion != null
                                && completion.content() != null && !completion.content().isEmpty()) {
                            var delta = new ChatCompletionChunk.Delta("assistant", completion.content());
                            var choice = new ChatCompletionChunk.Choice(0, delta, null, null);
                            var event = new ChatCompletionChunk(
                                    id, "chat.completion.chunk", created, modelName, List.of(choice));
                            emitter.emit(toJson(event));
                        }
                        var delta = new ChatCompletionChunk.Delta(null, null);
                        var choice = new ChatCompletionChunk.Choice(0, delta, null, reason);
                        var event = new ChatCompletionChunk(id, "chat.completion.chunk", created, modelName, List.of(choice));
                        emitter.emit(toJson(event));
                        if (request.includeUsage()) {
                            emitter.emit(toJson(ChatCompletionChunk.usage(
                                    id, created, modelName, ChatCompletionObject.usageOf(completion))));
                        }
                        emitter.emit("[DONE]");
                        emitter.complete();
                    });
                }
            });

            emitter.onTermination(() -> {
                smile.llm.engine.GenerationHandle h = handleRef.get();
                if (h != null) {
                    h.abort();
                }
                try {
                    publisher.close();
                } catch (Exception ignored) {
                }
            });

            executor.supplyAsync(() -> {
                try {
                    var handle = service.submitCompletion(request, publisher);
                    handleRef.set(handle);
                    if (emitter.isCancelled()) {
                        handle.abort();
                    }
                    var completion = handle.future().join();
                    resultFuture.complete(completion);
                    if (!publisher.isClosed()) {
                        publisher.close();
                    }
                    return completion;
                } catch (Throwable t) {
                    resultFuture.completeExceptionally(t);
                    if (!publisher.isClosed()) {
                        publisher.close();
                    }
                    return null;
                }
            });
        });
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
        if (!service.isAvailable()) {
            throw new ServiceUnavailableException();
        }
        if (!service.acceptsModel(request.model)) {
            throw new NotFoundException(
                    "The model `" + request.model + "` does not exist or is not loaded (loaded: `"
                            + service.modelName() + "`)");
        }
    }

    private static String newCompletionId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new RuntimeException("Failed to serialize SSE chunk", e);
        }
    }
}
