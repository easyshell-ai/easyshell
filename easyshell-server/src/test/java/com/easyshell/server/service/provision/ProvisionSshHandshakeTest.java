package com.easyshell.server.service.provision;

import com.jcraft.jsch.JSch;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.net.ServerSocket;
import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Isolated child sshd only: synthetic host/client keys, loopback high port, no system edits. */
class ProvisionSshHandshakeTest {
    @BeforeAll
    static void requiresRootSshd() {
        assumeTrue("root".equals(System.getProperty("user.name")), "isolated sshd requires root");
        assumeTrue(Files.isExecutable(Path.of("/usr/sbin/sshd")), "sshd is not installed");
    }

    @Test void realJschPinsNondefaultPortRejectsUnknownAndChangedKeys()throws Exception{
        Path dir=Files.createTempDirectory("host-ssh-proof-",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Process daemon=null;
        try{
            generate(dir.resolve("host"));generate(dir.resolve("other"));generate(dir.resolve("client"));
            Path authorized=dir.resolve("authorized_keys");Files.copy(dir.resolve("client.pub"),authorized);
            Files.setPosixFilePermissions(authorized,PosixFilePermissions.fromString("rw-------"));
            int port;try(var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){port=socket.getLocalPort();}
            assertThat(port).isGreaterThan(1024);
            Path config=dir.resolve("sshd_config");
            Files.writeString(config,"ListenAddress 127.0.0.1\nPort "+port+"\nHostKey "+dir.resolve("host")+"\nPidFile "+dir.resolve("pid")+"\nAuthorizedKeysFile "+authorized+"\nStrictModes yes\nPermitRootLogin prohibit-password\nPubkeyAuthentication yes\nPasswordAuthentication no\nKbdInteractiveAuthentication no\nUsePAM no\nAllowUsers root\nAllowAgentForwarding no\nAllowTcpForwarding no\nX11Forwarding no\nPermitTunnel no\nGatewayPorts no\nPermitUserEnvironment no\nForceCommand /bin/true\nLogLevel VERBOSE\n");
            // StrictModes rejects /tmp ancestry even for a root-private child. The isolated
            // daemon may read only this generated public key via a trusted fixed executable;
            // no system authorized_keys is consulted and StrictModes remains enabled.
            Files.writeString(config,"AuthorizedKeysCommand /bin/cat "+authorized+"\nAuthorizedKeysCommandUser root\n",StandardOpenOption.APPEND);
            daemon=new ProcessBuilder("/usr/sbin/sshd","-D","-e","-f",config.toString()).redirectErrorStream(true).redirectOutput(dir.resolve("sshd.log").toFile()).start();
            boolean listening=false;
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(System.nanoTime()<until&&daemon.isAlive()){
                try(var socket=new java.net.Socket()){socket.connect(new java.net.InetSocketAddress("127.0.0.1",port),100);listening=true;break;}
                catch(java.io.IOException pending){Thread.sleep(25);}
            }
            assertThat(listening).as("fixture sshd started; diagnostics: %s",dir.resolve("sshd.log")).isTrue();
            String actual=Files.readString(dir.resolve("host.pub")).trim();
            String changed=Files.readString(dir.resolve("other.pub")).trim();
            Path known=dir.resolve("known_hosts");
            Files.writeString(known,"[127.0.0.1]:"+port+" "+actual+"\n");
            try{connect(dir,known,port);}catch(Exception failed){throw new AssertionError(Files.readString(dir.resolve("sshd.log")),failed);}
            Files.writeString(known,"");
            assertThatThrownBy(()->connect(dir,known,port)).isInstanceOf(com.jcraft.jsch.JSchException.class);
            Files.writeString(known,"[127.0.0.1]:"+port+" "+changed+"\n");
            assertThatThrownBy(()->connect(dir,known,port)).isInstanceOf(com.jcraft.jsch.JSchException.class);
        }finally{
            if(daemon!=null){daemon.destroy();if(!daemon.waitFor(3,TimeUnit.SECONDS)){daemon.destroyForcibly();daemon.waitFor(3,TimeUnit.SECONDS);}}
            // Delete only this test's explicitly created flat fixture files.
            try(var files=Files.list(dir)){for(Path file:files.toList())Files.deleteIfExists(file);}
            Files.deleteIfExists(dir);
        }
    }
    private void generate(Path key)throws Exception{
        var p=new ProcessBuilder("/usr/bin/ssh-keygen","-q","-t","ed25519","-N","","-f",key.toString()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(p.waitFor(5,TimeUnit.SECONDS)).isTrue();assertThat(p.exitValue()).isZero();
    }
    private void connect(Path dir,Path known,int port)throws Exception{
        var jsch=new JSch();jsch.setKnownHosts(known.toString());jsch.addIdentity(dir.resolve("client").toString());
        var session=jsch.getSession("root","127.0.0.1",port);session.setConfig("StrictHostKeyChecking","yes");session.setConfig("PreferredAuthentications","publickey");
        try{session.connect(3000);assertThat(session.isConnected()).isTrue();}finally{session.disconnect();jsch.removeAllIdentity();}
    }
}
