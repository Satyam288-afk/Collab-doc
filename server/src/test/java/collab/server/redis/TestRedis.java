package collab.server.redis;

import org.testcontainers.containers.GenericContainer;

/** A real Redis, which tests can pause to cut it off without changing its address. */
public final class TestRedis implements AutoCloseable {

    private final GenericContainer<?> container =
            new GenericContainer<>("redis:8.8-alpine").withExposedPorts(6379);

    public TestRedis() {
        container.start();
    }

    public String url() {
        return "redis://" + container.getHost() + ":" + container.getMappedPort(6379);
    }

    /** Connections stay open but nothing gets through, as in a network partition. */
    public void pause() {
        container.getDockerClient().pauseContainerCmd(container.getContainerId()).exec();
    }

    public void resume() {
        container.getDockerClient().unpauseContainerCmd(container.getContainerId()).exec();
    }

    @Override
    public void close() {
        container.stop();
    }
}
