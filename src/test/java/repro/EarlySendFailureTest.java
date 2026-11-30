package repro;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.ErrorCode;
import org.eclipse.jetty.http2.api.Session;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.client.HTTP2Client;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.frames.ResetFrame;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

/**
 * An h2c client resets its stream while a controller that returns a {@link ResponseBodyEmitter} is still running.
 * The emitter has a short timeout, so the container ends the request either way. Each test expects the emitter's
 * callbacks to hear how the request ended, as the container's {@link AsyncListener} does.
 */
class EarlySendFailureTest {

    static final List<String> emitterEvents = new CopyOnWriteArrayList<>();

    static final List<String> containerEvents = new CopyOnWriteArrayList<>();

    static volatile CountDownLatch containerCompleted;

    static volatile CountDownLatch reached;

    static volatile CountDownLatch release;

    static volatile boolean sendEarly;

    private Server server;

    private HTTP2Client client;

    private Session session;

    @BeforeEach
    void setUp() throws Exception {
        emitterEvents.clear();
        containerEvents.clear();
        containerCompleted = new CountDownLatch(1);
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);

        AnnotationConfigWebApplicationContext spring = new AnnotationConfigWebApplicationContext();
        spring.register(WebConfig.class);
        ServletHolder dispatcher = new ServletHolder(new DispatcherServlet(spring));
        dispatcher.setAsyncSupported(true);
        FilterHolder asyncEvents = new FilterHolder(new AsyncEvents());
        asyncEvents.setAsyncSupported(true);
        ServletContextHandler context = new ServletContextHandler();
        context.addServlet(dispatcher, "/");
        context.addFilter(asyncEvents, "/*", EnumSet.of(DispatcherType.REQUEST));

        server = new Server();
        ServerConnector connector = new ServerConnector(server, new HTTP2CServerConnectionFactory(new HttpConfiguration()));
        server.addConnector(connector);
        server.setHandler(context);
        server.start();

        client = new HTTP2Client();
        client.start();
        session = client.connect(new InetSocketAddress("localhost", connector.getLocalPort()), new Session.Listener() {})
                .get(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        client.stop();
        server.stop();
    }

    @Test
    void resetAfterEarlySend() throws Exception {
        testReset(true);
    }

    /**
     * Passes: with nothing to replay, the emitter registers its callbacks.
     */
    @Test
    void resetWithoutEarlySend() throws Exception {
        testReset(false);
    }

    private void testReset(boolean sendEarly) throws Exception {

        // given a request whose controller has created its emitter, and sent on it if sendEarly
        EarlySendFailureTest.sendEarly = sendEarly;
        Stream stream = newGetStream();
        assertTrue(reached.await(5, TimeUnit.SECONDS));

        // when the client resets the stream before the controller returns
        stream.reset(new ResetFrame(stream.getId(), ErrorCode.CANCEL_STREAM_ERROR.code)).get(5, TimeUnit.SECONDS);
        // give the server time to process the reset before the controller returns
        Thread.sleep(1000);
        release.countDown();

        // then once the container has ended the request, the emitter has heard
        assertTrue(containerCompleted.await(10, TimeUnit.SECONDS), "container ends the request");
        assertTrue(emitterEvents.contains("onCompletion"),
                "emitter events " + emitterEvents + ", container events " + containerEvents);
    }

    private Stream newGetStream() throws Exception {
        MetaData.Request request = new MetaData.Request("GET", HttpURI.from("http://localhost/stream"),
                HttpVersion.HTTP_2, HttpFields.EMPTY);
        return session.newStream(new HeadersFrame(request, null, true), new Stream.Listener() {})
                .get(5, TimeUnit.SECONDS);
    }

    @Configuration
    @EnableWebMvc
    @Import(StreamController.class)
    static class WebConfig {
    }

    @RestController
    static class StreamController {

        @GetMapping("/stream")
        ResponseBodyEmitter stream() throws Exception {
            ResponseBodyEmitter emitter = new ResponseBodyEmitter(2000L);
            emitter.onTimeout(() -> emitterEvents.add("onTimeout"));
            emitter.onError(e -> emitterEvents.add("onError"));
            emitter.onCompletion(() -> emitterEvents.add("onCompletion"));
            if (sendEarly) {
                emitter.send("a\n");
            }
            reached.countDown();
            release.await();
            return emitter;
        }
    }

    /**
     * Records the container's async events for the request.
     */
    static class AsyncEvents implements Filter {

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            chain.doFilter(request, response);
            if (request.isAsyncStarted()) {
                request.getAsyncContext().addListener(new AsyncListener() {
                    @Override
                    public void onComplete(AsyncEvent event) {
                        containerEvents.add("onComplete");
                        containerCompleted.countDown();
                    }

                    @Override
                    public void onTimeout(AsyncEvent event) {
                        containerEvents.add("onTimeout");
                    }

                    @Override
                    public void onError(AsyncEvent event) {
                        containerEvents.add("onError");
                    }

                    @Override
                    public void onStartAsync(AsyncEvent event) {
                    }
                });
            }
        }
    }
}
