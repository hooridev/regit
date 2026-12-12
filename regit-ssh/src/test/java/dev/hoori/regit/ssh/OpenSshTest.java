package dev.hoori.regit.ssh;

import dev.hoori.regit.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static dev.hoori.regit.RemoteException.Reason.*;

/** Only loopback and ephemeral keys. Never consult a developer's SSH agent, config or known_hosts. */
class OpenSshTest {
    @TempDir Path tmp;
    private Process server;
    private int port;

    private void key(String name) throws Exception {
        Process keygen = new ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", tmp.resolve(name).toString())
                .redirectErrorStream(true).start();
        assertEquals(0, keygen.waitFor(), () -> "Unable to generate test key " + name);
    }

    private OpenSsh client(String identity) throws IOException {
        return OpenSsh.withConfig(Files.writeString(tmp.resolve(identity + ".conf"), """
                Host local-test 127.0.0.1
                    HostName 127.0.0.1
                    Port %d
                    IdentityAgent none
                    IdentitiesOnly yes
                    IdentityFile "%s"
                    UserKnownHostsFile "%s"
                    GlobalKnownHostsFile none
                    ConnectTimeout 5
                """.formatted(port, tmp.resolve(identity), tmp.resolve("known_hosts"))));
    }

    @BeforeEach void start() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/sbin/sshd")), "Requires OpenSSH server");
        key("host");
        key("user");
        key("other");
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { port = socket.getLocalPort(); }
        Files.writeString(tmp.resolve("known_hosts"), "[127.0.0.1]:" + port + " " + Files.readString(tmp.resolve("host.pub")));
        var config = Files.writeString(tmp.resolve("sshd_config"), """
                ListenAddress 127.0.0.1
                Port %d
                HostKey "%s"
                PidFile "%s"
                AuthorizedKeysFile "%s"
                PasswordAuthentication no
                KbdInteractiveAuthentication no
                AuthenticationMethods publickey
                AllowUsers %s
                DisableForwarding yes
                StrictModes no
                """.formatted(port, tmp.resolve("host"), tmp.resolve("sshd.pid"), tmp.resolve("user.pub"),
                System.getProperty("user.name")));
        Path log = tmp.resolve("sshd.log");
        server = new ProcessBuilder("/usr/sbin/sshd", "-D", "-e", "-f", config.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        for (int i = 0; i < 100 && server.isAlive(); i++) {
            if (Files.readString(log).contains("Server listening")) return;
            Thread.sleep(25);
        }
        fail(Files.readString(log));
    }

    @AfterEach void stop() throws Exception {
        if (server != null) {
            server.destroy();
            if (!server.waitFor(5, TimeUnit.SECONDS)) server.destroyForcibly();
        }
    }

    @Test @Timeout(45) void clonePushFetchPullAndDeleteWithOpenSsh() throws Exception {
        Path bare = tmp.resolve("remote's repo.git");
        var central = Repository.initBare(bare, "trunk");
        String url = "ssh://" + System.getProperty("user.name") + "@127.0.0.1:" + port + bare.toUri().getRawPath();
        var ssh = client("user");
        var fetch = FetchOptions.defaults().ssh(ssh);
        var push = PushOptions.defaults().ssh(ssh);
        Path work = tmp.resolve("work");
        var local = Repository.init(work, "trunk").withAuthor("Dev", "dev@example.org");
        var origin = local.addRemote("origin", "local-test:" + bare);
        Files.writeString(work.resolve("note"), "one\n");
        local.stageAll();
        Commit first = local.commit("first\n");
        local.push(origin, push.setUpstream());
        assertEquals(first.id(), central.resolve("HEAD"));
        central.createTag("v1", first);
        Path dest = tmp.resolve("copy");
        var copy = Repository.cloneFrom(url, dest, fetch).withAuthor("Dev", "dev@example.org");
        assertEquals(first.id(), copy.resolve("v1"));
        assertEquals("trunk", copy.branch());
        assertEquals("one\n", Files.readString(dest.resolve("note")));
        assertTrue(copy.fetch("origin", fetch).updated().isEmpty());
        Files.writeString(work.resolve("note"), "two\n");
        Commit second = local.commitAll("second\n");
        local.push(origin, push.forceWithLease());
        local.push(origin, local.currentBranch(), "other", push);
        assertEquals(STALE_LEASE, assertThrows(RemoteException.class,
                () -> local.push(origin, push.forceWithLease(first))).reason());
        assertEquals(NON_FAST_FORWARD, assertThrows(RemoteException.class,
                () -> copy.push(copy.remote("origin"), push)).reason());
        copy.pull(copy.remote("origin"), fetch);
        assertEquals(second.id(), copy.resolve("HEAD"));
        assertEquals("two\n", Files.readString(dest.resolve("note")));
        copy.deleteRemoteBranch(copy.remoteBranch("origin", "other"), push.forceWithLease());
        assertThrows(IOException.class, () -> central.resolve("other"));
        assertEquals(1, local.fetch(origin, fetch.prune()).pruned().size());
        var wrong = FetchOptions.defaults().ssh(client("other"));
        assertEquals(AUTHENTICATION, assertThrows(RemoteException.class, () -> copy.fetch("origin", wrong)).reason());
        Files.writeString(tmp.resolve("known_hosts"), "");
        assertEquals(CONNECTION, assertThrows(RemoteException.class, () -> copy.fetch("origin", fetch)).reason());
    }
}
