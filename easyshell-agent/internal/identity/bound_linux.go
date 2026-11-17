//go:build linux

package identity

import (
	"encoding/json"
	"errors"
	"golang.org/x/sys/unix"
	"io"
	"os"
	"path/filepath"
)

type ownership struct {
	Server         string `json:"server"`
	IdentityServer string `json:"identity_server,omitempty"`
	Generation     int64  `json:"generation"`
}

// PrepareDirectory validates/creates only the private directory. Callers check
// separation from served trees before writing any key material with LoadBound.
func PrepareDirectory(dir string) error {
	if !filepath.IsAbs(dir) || filepath.Clean(dir) != dir || dir == "/" {
		return errors.New("identity: invalid directory")
	}
	fd, err := openDirectory(dir)
	if err == nil {
		unix.Close(fd)
	}
	return err
}

// LoadBound pins the trusted server and generation separately from the key, so
// losing a key cannot silently manufacture a replacement for an enrolled host.
func LoadBound(dir, agentID, server string, generation int64) (*Identity, error) {
	return LoadBoundOrigins(dir, agentID, server, server, generation)
}

// LoadBoundOrigins pins both routes. The same-origin representation remains
// byte/schema compatible with existing ownership; changing either route never
// migrates an existing installation implicitly.
func LoadBoundOrigins(dir, agentID, server, identityServer string, generation int64) (*Identity, error) {
	if !filepath.IsAbs(dir) || filepath.Clean(dir) != dir || dir == "/" {
		return nil, errors.New("identity: invalid directory")
	}
	if server == "" || identityServer == "" || generation <= 0 {
		return nil, errors.New("identity: invalid ownership")
	}
	fd, err := openDirectory(dir)
	if err != nil {
		return nil, err
	}
	defer unix.Close(fd)
	want := ownership{Server: server, Generation: generation}
	if identityServer != server {
		want.IdentityServer = identityServer
	}
	b, err := readPrivate(fd, "ownership.json")
	if err == nil {
		var got ownership
		if json.Unmarshal(b, &got) != nil || got != want {
			return nil, errors.New("identity: server or generation changed; human reauthorization required")
		}
		id, e := readIdentity(fd, agentID)
		if e != nil {
			return nil, errors.New("identity: enrolled key missing or unsafe; human reauthorization required")
		}
		return id, nil
	}
	if !errors.Is(err, unix.ENOENT) {
		return nil, err
	}
	id, err := LoadOrCreate(dir, agentID)
	if err != nil {
		return nil, err
	}
	b, _ = json.Marshal(want)
	// Exclusive creation never overwrites an existing installation's ownership.
	f, err := unix.Openat(fd, "ownership.json", unix.O_WRONLY|unix.O_CREAT|unix.O_EXCL|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0600)
	if errors.Is(err, unix.EEXIST) {
		return LoadBoundOrigins(dir, agentID, server, identityServer, generation)
	}
	if err != nil {
		return nil, err
	}
	file := os.NewFile(uintptr(f), "ownership.json")
	_, err = file.Write(b)
	if err == nil {
		err = file.Sync()
	}
	closeErr := file.Close()
	if err == nil {
		err = closeErr
	}
	if err == nil {
		err = unix.Fsync(fd)
	}
	return id, err
}

func IsEnrolled(dir string) (bool, error) {
	fd, err := openDirectory(dir)
	if err != nil {
		return false, err
	}
	defer unix.Close(fd)
	b, err := readPrivate(fd, "enrolled")
	if errors.Is(err, unix.ENOENT) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if string(b) != "bound-v1" {
		return false, errors.New("identity: invalid enrollment marker")
	}
	return true, nil
}

func MarkEnrolled(dir string) error {
	fd, err := openDirectory(dir)
	if err != nil {
		return err
	}
	defer unix.Close(fd)
	n, err := unix.Openat(fd, "enrolled", unix.O_WRONLY|unix.O_CREAT|unix.O_EXCL|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0600)
	if errors.Is(err, unix.EEXIST) {
		_, err = IsEnrolled(dir)
		return err
	}
	if err != nil {
		return err
	}
	f := os.NewFile(uintptr(n), "enrolled")
	_, err = f.WriteString("bound-v1")
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err == nil {
		err = closeErr
	}
	if err == nil {
		err = unix.Fsync(fd)
	}
	return err
}

func readPrivate(dirfd int, name string) ([]byte, error) {
	fd, err := unix.Openat(dirfd, name, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	f := os.NewFile(uintptr(fd), name)
	defer f.Close()
	var st unix.Stat_t
	if err = unix.Fstat(fd, &st); err != nil {
		return nil, err
	}
	if st.Mode&unix.S_IFMT != unix.S_IFREG || st.Mode&07777 != 0600 || st.Uid != uint32(os.Geteuid()) || st.Nlink != 1 || st.Size > 4096 {
		return nil, errors.New("identity: unsafe private file")
	}
	return io.ReadAll(io.LimitReader(f, 4097))
}

// ReadEnrollmentFile accepts only an owner-private regular, non-symlink file.
// The server atomically consumes its token; retaining the private file permits
// recovery after an ambiguous network failure without exposing it in argv.
func ReadEnrollmentFile(path string) ([]byte, error) {
	fd, err := unix.Open(path, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, errors.New("identity: cannot open enrollment file")
	}
	f := os.NewFile(uintptr(fd), "enrollment")
	defer f.Close()
	var st unix.Stat_t
	if err = unix.Fstat(fd, &st); err != nil {
		return nil, err
	}
	if st.Mode&unix.S_IFMT != unix.S_IFREG || st.Mode&07777 != 0600 || st.Uid != uint32(os.Geteuid()) || st.Nlink != 1 || st.Size > 128 {
		return nil, errors.New("identity: unsafe enrollment file")
	}
	return io.ReadAll(io.LimitReader(f, 129))
}
