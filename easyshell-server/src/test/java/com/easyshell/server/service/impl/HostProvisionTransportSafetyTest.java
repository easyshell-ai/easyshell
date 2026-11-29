package com.easyshell.server.service.impl;

import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.provision.HostProvisionOwner;
import com.easyshell.server.service.provision.HostProvisionSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostProvisionTransportSafetyTest {
    @TempDir Path temp;
    @Test void h2OwnershipIsDatabaseScopedNotFilesystemScoped() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:owner_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        var first=new HostProvisionOwner(source);var second=new HostProvisionOwner(source);
        try {
            first.acquire();
            assertThat(first.valid()).isTrue();
            assertThatThrownBy(second::acquire).hasMessage("Provision owner already active");
            second.close();
            assertThat(first.valid()).isTrue();
        } finally {first.close();second.close();}
        var third=new HostProvisionOwner(source);
        try{third.acquire();assertThat(third.valid()).isTrue();}finally{third.close();}
    }
    @Test void runtimeDirectoryRejectsSymlinksAndNonPrivateDirectory() throws Exception {
        var settings=new HostProvisionSettings(mock(SystemConfigRepository.class));
        Path privateDir=temp.resolve("private");
        ReflectionTestUtils.setField(settings,"runtime",privateDir.toString());settings.prepareRuntime();
        assertThat(Files.getPosixFilePermissions(privateDir)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        Path link=temp.resolve("link");Files.createSymbolicLink(link,privateDir);
        ReflectionTestUtils.setField(settings,"runtime",link.resolve("child").toString());
        assertThatThrownBy(settings::prepareRuntime).hasMessage("UNSAFE_RUNTIME_DIRECTORY");
        Files.setPosixFilePermissions(privateDir,PosixFilePermissions.fromString("rwxr-xr-x"));
        ReflectionTestUtils.setField(settings,"runtime",privateDir.toString());
        assertThatThrownBy(settings::prepareRuntime).hasMessage("UNSAFE_RUNTIME_DIRECTORY");
    }
}
