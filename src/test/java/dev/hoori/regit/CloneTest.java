package dev.hoori.regit;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.hoori.regit.InteropTest.*;
import static dev.hoori.regit.RemoteException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class CloneTest {
    @TempDir Path tmp;

    @Test void clonePackedRefsTagsAndCustomDefaultIntoEmptyDirectory() throws Exception {
        Path source = tmp.resolve("source");
        var repo = Repository.init(source, "trunk").withAuthor(WHO);
        Files.writeString(source.resolve("a"), "first");
        repo.stageAll();
        Commit first = repo.commit("base\n");
        repo.createBranch("topic/sub");
        git(source, "tag", "light");
        git(source, "tag", "-a", "v1", "-m", "annotated");
        Files.writeString(source.resolve("a"), "next");
        Commit second = repo.commitAll("next\n");
        git(source, "gc", "--prune=now");
        Path root = Files.createDirectory(tmp.resolve("dest"));
        var copy = Repository.cloneFrom(source, root);
        assertEquals(second.id(), copy.resolve("HEAD"));
        assertEquals(first.id(), copy.resolve("origin/topic/sub"));
        assertEquals("trunk", copy.branch());
        assertEquals("next", Files.readString(root.resolve("a")));
        assertEquals("origin/trunk", git(root, "rev-parse", "--abbrev-ref", "@{u}"));
        assertEquals("refs/remotes/origin/trunk", git(root, "symbolic-ref", "refs/remotes/origin/HEAD"));
        assertEquals(git(source, "show-ref", "--tags", "-d"), git(root, "show-ref", "--tags", "-d"));
        assertEquals("", git(root, "status", "--porcelain"));
        assertEquals("", git(root, "fsck", "--full"));
        var topic = Repository.cloneFrom(source.toUri().toString(), tmp.resolve("topic"), "topic/sub", FetchOptions.defaults());
        assertEquals(first.id(), topic.resolve("HEAD"));
        assertEquals("topic/sub", topic.branchTracking().orElseThrow().upstream().branch());
        assertEquals(second.id(), topic.resolve("origin/HEAD"));
    }

    @Test void cloneUnbornBranchAndPreserveDestinationsOnFailure() throws Exception {
        Path source = tmp.resolve("empty.git");
        Repository.initBare(source, "next");
        Path dest = tmp.resolve("new");
        var copy = Repository.cloneFrom(source, dest);
        assertEquals(Optional.empty(), copy.head());
        assertEquals("next", copy.branch());
        assertEquals("refs/heads/next", git(dest, "config", "branch.next.merge"));
        Path keep = Files.writeString(dest.resolve("keep"), "valuable");
        assertThrows(IOException.class, () -> Repository.cloneFrom(source, dest));
        assertEquals("valuable", Files.readString(keep));
        Path empty = Files.createDirectory(tmp.resolve("existing"));
        assertThrows(IOException.class, () -> Repository.cloneFrom(source.toString(), empty, "missing", FetchOptions.defaults()));
        try (var files = Files.list(empty)) { assertTrue(files.findAny().isEmpty()); }
        Path missing = tmp.resolve("missing");
        assertThrows(IOException.class, () -> Repository.cloneFrom(tmp.resolve("no-source"), missing));
        assertFalse(Files.exists(missing));
    }

    @Test void httpAuthorizationAppliesToDiscoveryAndRpcForClonePullAndPush() throws Exception {
        var bare = Repository.initBare(tmp.resolve("bare"), "trunk");
        var handler = bare.httpHandler(GitHttpHandler.Access.READ_WRITE);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        server.createContext("/repo.git", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer fixture".equals(auth) && !"Basic dTpw".equals(auth)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            requests.incrementAndGet();
            handler.handle(exchange);
        });
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/repo.git";
            Path work = tmp.resolve("work");
            var repo = Repository.init(work, "trunk").withAuthor(WHO);
            var origin = repo.addRemote("origin", url);
            Files.writeString(work.resolve("a"), "one");
            repo.stageAll();
            Commit first = repo.commit("first\n");
            var push = PushOptions.defaults().credentials(HttpCredentials.basic("u", "p")).httpClient(client).setUpstream();
            var fetch = FetchOptions.defaults().httpClient(client).credentials(HttpCredentials.bearer("fixture")).prune();
            Path dest = tmp.resolve("copy");
            assertEquals(AUTHENTICATION, assertThrows(RemoteException.class, () -> Repository.cloneFrom(url, dest)).reason());
            assertFalse(Files.exists(dest));
            repo.push(origin, push);
            var copy = Repository.cloneFrom(url, dest, fetch).withAuthor(WHO);
            assertEquals(4, requests.get());
            assertEquals("trunk", copy.branch());
            assertEquals(first.id(), copy.resolve("HEAD"));
            assertFalse(Files.readString(copy.gitDir().resolve("config")).contains("fixture"));
            Files.writeString(work.resolve("a"), "two");
            Commit second = repo.commitAll("second\n");
            repo.push(origin, push);
            copy.pull(copy.remote("origin"), fetch);
            assertEquals(second.id(), copy.resolve("HEAD"));
            assertEquals("two", Files.readString(dest.resolve("a")));
            assertEquals(8, requests.get());
            copy.fetch("origin", fetch);
            assertEquals(9, requests.get());
            assertEquals(STALE_LEASE, assertThrows(RemoteException.class, () ->
                    repo.push(origin, push.forceWithLease(first))).reason());
            assertThrows(IOException.class, () -> repo.addRemote("bad", "https://u:p@example.org/a"));
        } finally { server.stop(0); }
    }

    @Test void truncatedAdvertisementClosesSessionAndLeavesNoClone() throws Exception {
        var closed = new AtomicInteger();
        var fetch = FetchOptions.defaults().ssh((endpoint, service) -> new SshTransport.Session() {
            @Override public InputStream input() { return new ByteArrayInputStream(new byte[] { '0', '0' }); }
            @Override public OutputStream output() { return OutputStream.nullOutputStream(); }
            @Override public void close() { closed.incrementAndGet(); }
        });
        Path dest = tmp.resolve("partial");
        assertEquals(PROTOCOL, assertThrows(RemoteException.class,
                () -> Repository.cloneFrom("host:repo", dest, fetch)).reason());
        assertEquals(1, closed.get());
        assertFalse(Files.exists(dest));
    }

    @Test void sshEndpointsAndTransportErrorsAreExplicit() throws Exception {
        assertEquals(new SshTransport.Endpoint("git", "host", -1, "path/a.git"), SshRemote.parse("git@host:path/a.git"));
        assertEquals(new SshTransport.Endpoint(null, "::1", 2222, "/a b"), SshRemote.parse("ssh://[::1]:2222/a%20b"));
        assertFalse(SshRemote.matches("C:/work"));
        assertFalse(SshRemote.matches("./dir/a:b"));
        assertThrows(IOException.class, () -> SshRemote.parse("ssh://u:password@host/repo"));
        var repo = Repository.init(tmp.resolve("repo"));
        var remote = repo.addRemote("origin", "host:path");
        assertEquals(CONNECTION, assertThrows(RemoteException.class, () -> repo.fetch(remote)).reason());
        var options = FetchOptions.defaults().ssh((endpoint, service) -> {
            assertEquals(SshTransport.Service.UPLOAD_PACK, service);
            throw new RemoteException(AUTHENTICATION, "Authentication failed");
        });
        assertEquals(AUTHENTICATION, assertThrows(RemoteException.class, () -> repo.fetch(remote, options)).reason());
    }
}
