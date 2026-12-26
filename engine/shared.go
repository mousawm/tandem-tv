package main

import (
	"bufio"
	"context"
	"crypto/sha1"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/hirochachacha/go-smb2"
)

// The shared side of Tandem: keeps recordings on a folder of a computer or NAS (SMB), or on
// Nextcloud and anything else that speaks WebDAV. It runs as a process of its own, started with
// -shared, so that nothing about torrents has a say in it.

type share struct {
	Address string `json:"address"`
	User    string `json:"user"`
	Pass    string `json:"pass"`
}

// remote is a folder somewhere else.
type remote interface {
	// check makes sure files can be put there. It gives back the address that worked and the room left, or -1.
	check(ctx context.Context) (string, int64, error)
	// put copies a file there and tells how far it has come.
	put(ctx context.Context, from *os.File, size int64, name string, tell func(int64)) error
	remove(ctx context.Context, name string) error
	// size is how large a file there is, or -1.
	size(ctx context.Context, name string) int64
	serve(w http.ResponseWriter, r *http.Request, name string)
}

// What the person is told. The app translates these.
var (
	errReach   = errors.New("Couldn't reach your storage. Check the address and this TV's connection.")
	errTrust   = errors.New("This TV doesn't trust the certificate of your storage.")
	errLogin   = errors.New("Your storage didn't accept the user name or password.")
	errDenied  = errors.New("Your storage doesn't let you save files in that folder.")
	errFolder  = errors.New("That folder doesn't exist on your storage.")
	errFull    = errors.New("Your storage is full.")
	errMissing = errors.New("The recording isn't on your storage any more.")
	errTaken   = errors.New("taken")
	errShort   = errors.New("The recording didn't arrive whole.")
)

func open(s share) (remote, error) {
	a := strings.TrimSpace(strings.ReplaceAll(s.Address, "\\", "/"))
	if l := strings.ToLower(a); strings.HasPrefix(l, "http://") || strings.HasPrefix(l, "https://") {
		u, err := url.Parse(strings.TrimRight(a, "/"))
		if err != nil || u.Host == "" {
			return nil, errors.New("The WebDAV address isn't a web address.")
		}
		u.User, u.RawQuery, u.Fragment = nil, "", ""
		return &dav{base: u, share: s}, nil
	}
	if len(a) > 4 && strings.EqualFold(a[:4], "smb:") {
		a = a[4:]
	}
	parts := strings.FieldsFunc(a, func(r rune) bool { return r == '/' })
	if len(parts) == 0 {
		return nil, errReach
	}
	x := &smb{host: parts[0], share: s}
	if len(parts) > 1 {
		x.name = parts[1]
		x.folder = strings.Join(parts[2:], "/")
	}
	return x, nil
}

func sharedMain() {
	yield()
	token := newToken()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		fatal(err)
	}
	go http.Serve(ln, http.StripPrefix("/"+token, sharedMux()))
	fmt.Printf("READY http://%s/%s\n", ln.Addr(), token)
	io.Copy(io.Discard, os.Stdin)
}

func sharedMux() *http.ServeMux {
	var mu sync.Mutex
	known := map[string]remote{}
	with := func(f func(w http.ResponseWriter, r *http.Request, x remote)) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			mu.Lock()
			x := known[r.PathValue("id")]
			mu.Unlock()
			if x == nil {
				fail(w, 404, errors.New("no such storage"))
				return
			}
			f(w, r, x)
		}
	}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /{id}", func(w http.ResponseWriter, r *http.Request) {
		var s share
		if err := json.NewDecoder(r.Body).Decode(&s); err != nil {
			fail(w, 400, err)
			return
		}
		x, err := open(s)
		if err != nil {
			fail(w, 400, err)
			return
		}
		mu.Lock()
		known[r.PathValue("id")] = x
		mu.Unlock()
		reply(w, 200, map[string]any{})
	})
	mux.HandleFunc("POST /{id}/check", with(func(w http.ResponseWriter, r *http.Request, x remote) {
		ctx, stop := context.WithTimeout(r.Context(), 40*time.Second)
		defer stop()
		at, free, err := x.check(ctx)
		if err != nil {
			fail(w, 502, err)
			return
		}
		reply(w, 200, map[string]any{"address": at, "free": free})
	}))
	// Answers with a line for how far it is every second, then "ok", "taken" when another file has
	// that name, or what went wrong.
	mux.HandleFunc("POST /{id}/move/{name}", with(func(w http.ResponseWriter, r *http.Request, x remote) {
		name := r.PathValue("name")
		f, err := os.Open(r.URL.Query().Get("from"))
		if err != nil || !plainName(name) {
			fail(w, 404, errMissing)
			return
		}
		defer f.Close()
		st, err := f.Stat()
		if err != nil {
			fail(w, 404, errMissing)
			return
		}
		ctx, stop := context.WithCancel(r.Context())
		defer stop()
		var at int64
		var pm sync.Mutex
		last := time.Now()
		done := make(chan error, 1)
		go func() {
			// It may have arrived in an earlier try whose answer got lost.
			switch n := x.size(ctx, name); {
			case n == st.Size():
				done <- nil
				return
			case n >= 0:
				done <- errTaken
				return
			}
			done <- x.put(ctx, f, st.Size(), name, func(n int64) {
				pm.Lock()
				if n != at {
					at, last = n, time.Now()
				}
				pm.Unlock()
			})
		}()
		tick := time.NewTicker(time.Second)
		defer tick.Stop()
		out := http.NewResponseController(w)
		for {
			select {
			case err := <-done:
				if err != nil {
					fmt.Fprintf(w, "%s\n", err)
				} else {
					fmt.Fprintln(w, "ok")
				}
				return
			case <-tick.C:
				pm.Lock()
				n, since := at, time.Since(last)
				pm.Unlock()
				// A storage that has everything may need a while to put it together.
				if limit := 90 * time.Second; n < st.Size() && since > limit || since > 15*time.Minute {
					stop()
				}
				fmt.Fprintln(w, n)
				out.Flush()
			}
		}
	}))
	file := with(func(w http.ResponseWriter, r *http.Request, x remote) {
		if name := r.PathValue("name"); plainName(name) {
			x.serve(w, r, name)
		} else {
			http.NotFound(w, r)
		}
	})
	mux.HandleFunc("GET /{id}/file/{name}", file)
	mux.HandleFunc("DELETE /{id}/file/{name}", with(func(w http.ResponseWriter, r *http.Request, x remote) {
		if name := r.PathValue("name"); plainName(name) {
			ctx, stop := context.WithTimeout(r.Context(), 30*time.Second)
			defer stop()
			if err := x.remove(ctx, name); err != nil && !errors.Is(err, errMissing) {
				fail(w, 502, err)
				return
			}
		}
		reply(w, 200, map[string]any{})
	}))
	return mux
}

func plainName(s string) bool {
	return s != "" && s != "." && s != ".." && !strings.ContainsAny(s, "/\\")
}

func kindOf(name string) string {
	switch strings.ToLower(path.Ext(name)) {
	case ".ts":
		return "video/mp2t"
	case ".mp4":
		return "video/mp4"
	case ".aac":
		return "audio/aac"
	}
	return "application/octet-stream"
}

// ---------- SMB

type smb struct {
	share
	host, name, folder string
	open               func(context.Context) (disk, error) // stands in for a real share in tests
}

// disk is what's needed of a shared folder once it's open.
type disk interface {
	MkdirAll(name string, perm os.FileMode) error
	OpenFile(name string, flag int, perm os.FileMode) (diskFile, error)
	Stat(name string) (os.FileInfo, error)
	Rename(from, to string) error
	Remove(name string) error
	room(name string) int64
	close()
}

type diskFile interface {
	io.ReadWriteSeeker
	io.Closer
	Stat() (os.FileInfo, error)
	Truncate(size int64) error
}

type mount struct {
	*smb2.Share
	s *smb2.Session
	c net.Conn
}

func (m *mount) OpenFile(name string, flag int, perm os.FileMode) (diskFile, error) {
	f, err := m.Share.OpenFile(name, flag, perm)
	if err != nil {
		return nil, err
	}
	return f, nil
}

func (m *mount) room(name string) int64 {
	if name == "" {
		name = "."
	}
	st, err := m.Statfs(name)
	if err != nil {
		return -1
	}
	return int64(st.AvailableBlockCount() * st.BlockSize() * max(1, st.FragmentSize()))
}

func (m *mount) close() {
	if m.Share != nil {
		m.Umount()
	}
	m.s.Logoff()
	m.c.Close()
}

func (x *smb) dial(ctx context.Context) (disk, error) {
	if x.open != nil {
		return x.open(ctx)
	}
	at := x.host
	if _, _, err := net.SplitHostPort(at); err != nil {
		at = net.JoinHostPort(strings.Trim(at, "[]"), "445")
	}
	c, err := (&net.Dialer{Timeout: 10 * time.Second}).DialContext(ctx, "tcp", at)
	if err != nil {
		return nil, errReach
	}
	user, domain := x.User, ""
	if d, u, ok := strings.Cut(strings.ReplaceAll(user, "\\", "/"), "/"); ok {
		domain, user = d, u
	}
	if user == "" {
		user = "guest"
	}
	hello, stop := context.WithTimeout(ctx, 15*time.Second)
	defer stop()
	s, err := (&smb2.Dialer{Initiator: &smb2.NTLMInitiator{User: user, Password: x.Pass, Domain: domain}}).DialContext(hello, c)
	if err != nil {
		c.Close()
		var re *smb2.ResponseError
		if errors.As(err, &re) {
			return nil, errLogin
		}
		return nil, errReach
	}
	// What the connection was made with ends with it; what follows has its own time.
	s = s.WithContext(ctx)
	m := &mount{s: s, c: c}
	if x.name == "" {
		names, err := s.ListSharenames()
		m.close()
		seen := []string{}
		for _, n := range names {
			if !strings.HasSuffix(n, "$") {
				seen = append(seen, n)
			}
		}
		if err != nil || len(seen) == 0 {
			return nil, errors.New("Add the shared folder's name after the address, such as smb://192.168.1.10/Videos.")
		}
		return nil, fmt.Errorf("Add one of its shared folders to the address: %s", strings.Join(seen, ", "))
	}
	sh, err := s.Mount(x.name)
	if err != nil {
		m.close()
		return nil, x.say(err)
	}
	m.Share = sh.WithContext(ctx)
	return m, nil
}

func (x *smb) at(name string) string { return path.Join(x.folder, name) }

// say puts an error in words.
func (x *smb) say(err error) error {
	if err == nil {
		return nil
	}
	var re *smb2.ResponseError
	if errors.As(err, &re) {
		switch re.Code {
		case 0xC000007F, 0xC0000044:
			return errFull
		case 0xC00000CC, 0xC000003A, 0xC0000034:
			return errFolder
		case 0xC0000022, 0xC00000A2:
			return errDenied
		case 0xC000006D, 0xC000006E, 0xC0000072, 0xC0000071:
			return errLogin
		}
	}
	if os.IsNotExist(err) {
		return errFolder
	}
	if os.IsPermission(err) {
		return errDenied
	}
	if errors.Is(err, syscall.ENOSPC) {
		return errFull
	}
	return errReach
}

func (x *smb) check(ctx context.Context) (string, int64, error) {
	m, err := x.dial(ctx)
	if err != nil {
		return "", 0, err
	}
	defer m.close()
	if x.folder != "" {
		if err := m.MkdirAll(x.folder, 0o777); err != nil {
			return "", 0, x.say(err)
		}
	}
	probe := x.at("tandem-check.tmp")
	f, err := m.OpenFile(probe, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o666)
	if err != nil {
		return "", 0, x.say(err)
	}
	_, err = f.Write([]byte("Tandem"))
	if e := f.Close(); err == nil {
		err = e
	}
	m.Remove(probe)
	if err != nil {
		return "", 0, x.say(err)
	}
	return "smb://" + path.Join(x.host, x.name, x.folder), m.room(x.folder), nil
}

func (x *smb) put(ctx context.Context, from *os.File, size int64, name string, tell func(int64)) error {
	m, err := x.dial(ctx)
	if err != nil {
		return err
	}
	defer m.close()
	part := x.at(name + ".part")
	f, err := m.OpenFile(part, os.O_RDWR|os.O_CREATE, 0o666)
	if err != nil {
		return x.say(err)
	}
	// Goes on where an earlier try stopped.
	at := int64(0)
	if st, err := f.Stat(); err == nil && st.Size() <= size {
		at = max(0, st.Size()-1<<20)
	} else if err == nil {
		f.Truncate(0)
	}
	if _, err := f.Seek(at, io.SeekStart); err != nil {
		f.Close()
		return x.say(err)
	}
	from.Seek(at, io.SeekStart)
	buf := make([]byte, 1<<20)
	for at < size {
		n, err := io.ReadFull(from, buf[:min(int64(len(buf)), size-at)])
		if err != nil {
			f.Close()
			return errShort
		}
		if _, err := f.Write(buf[:n]); err != nil {
			f.Close()
			return x.say(err)
		}
		at += int64(n)
		tell(at)
	}
	if err := f.Close(); err != nil {
		return x.say(err)
	}
	if st, err := m.Stat(part); err != nil || st.Size() != size {
		m.Remove(part)
		return errShort
	}
	m.Remove(x.at(name))
	return x.say(m.Rename(part, x.at(name)))
}

func (x *smb) size(ctx context.Context, name string) int64 {
	m, err := x.dial(ctx)
	if err != nil {
		return -1
	}
	defer m.close()
	if st, err := m.Stat(x.at(name)); err == nil {
		return st.Size()
	}
	return -1
}

func (x *smb) remove(ctx context.Context, name string) error {
	m, err := x.dial(ctx)
	if err != nil {
		return err
	}
	defer m.close()
	if err := m.Remove(x.at(name)); err != nil {
		if os.IsNotExist(err) {
			return errMissing
		}
		return x.say(err)
	}
	return nil
}

func (x *smb) serve(w http.ResponseWriter, r *http.Request, name string) {
	m, err := x.dial(r.Context())
	if err != nil {
		fail(w, 502, err)
		return
	}
	defer m.close()
	f, err := m.OpenFile(x.at(name), os.O_RDONLY, 0)
	if err != nil {
		fail(w, 404, errMissing)
		return
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		fail(w, 502, x.say(err))
		return
	}
	w.Header().Set("Content-Type", kindOf(name))
	http.ServeContent(w, r, name, st.ModTime(), &ahead{f: f, b: bufio.NewReaderSize(f, 1<<20)})
}

// ahead reads a megabyte at a time, since every read is a trip over the network.
type ahead struct {
	f io.ReadSeeker
	b *bufio.Reader
}

func (a *ahead) Read(p []byte) (int, error) { return a.b.Read(p) }
func (a *ahead) Seek(o int64, whence int) (int64, error) {
	if whence == io.SeekCurrent {
		o -= int64(a.b.Buffered())
	}
	n, err := a.f.Seek(o, whence)
	a.b.Reset(a.f)
	return n, err
}

// ---------- WebDAV

type dav struct {
	share
	base *url.URL
}

var web = &http.Client{Transport: &http.Transport{
	Proxy: http.ProxyFromEnvironment, DialContext: (&net.Dialer{Timeout: 12 * time.Second}).DialContext, ForceAttemptHTTP2: true,
	TLSHandshakeTimeout: 12 * time.Second, IdleConnTimeout: 60 * time.Second, WriteBufferSize: 256 << 10, ReadBufferSize: 256 << 10,
	// Following a redirect turns most of WebDAV's questions into another one, and may take the password elsewhere.
}, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

// chunk is how much goes to Nextcloud at once. Many servers refuse files that arrive in one large piece.
var chunk int64 = 64 << 20

func (x *dav) url(names ...string) string {
	u := *x.base
	for _, n := range names {
		u.Path = strings.TrimRight(u.Path, "/") + "/" + n
	}
	u.RawPath = ""
	return u.String()
}

func (x *dav) ask(ctx context.Context, method, at string, body io.Reader, size int64, more ...string) (*http.Response, error) {
	q, err := http.NewRequestWithContext(ctx, method, at, body)
	if err != nil {
		return nil, errReach
	}
	if body != nil {
		q.ContentLength = size
	}
	for i := 0; i+1 < len(more); i += 2 {
		q.Header.Set(more[i], more[i+1])
	}
	q.Header.Set("User-Agent", "Tandem")
	if x.User != "" {
		q.SetBasicAuth(x.User, x.Pass)
	}
	a, err := web.Do(q)
	if err != nil {
		var bad *tls.CertificateVerificationError
		if errors.As(err, &bad) {
			return nil, errTrust
		}
		return nil, errReach
	}
	return a, nil
}

// do is ask for when only the answer's number matters.
func (x *dav) do(ctx context.Context, method, at string, body io.Reader, size int64, more ...string) (int, string, error) {
	a, err := x.ask(ctx, method, at, body, size, more...)
	if err != nil {
		return 0, "", err
	}
	defer a.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(a.Body, 2<<20))
	return a.StatusCode, string(b), nil
}

func davError(code int) error {
	switch code {
	case 401:
		return errLogin
	case 403:
		return errDenied
	case 404, 409:
		return errFolder
	case 413:
		return errors.New("Your storage doesn't take files that large.")
	case 507:
		return errFull
	}
	return fmt.Errorf("Your storage answered %d.", code)
}

var quota = regexp.MustCompile(`quota-available-bytes[^>]*>\s*(\d+)`)

const quotaAsk = `<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:quota-available-bytes/></d:prop></d:propfind>`

func (x *dav) look(ctx context.Context) (int, string, error) {
	return x.do(ctx, "PROPFIND", x.url()+"/", strings.NewReader(quotaAsk), int64(len(quotaAsk)), "Depth", "0", "Content-Type", "application/xml")
}

func (x *dav) check(ctx context.Context) (string, int64, error) {
	if a, err := x.ask(ctx, "HEAD", x.url()+"/", nil, 0); err != nil {
		return "", 0, err
	} else {
		a.Body.Close()
		// Most only answer on https, and send what comes to http there.
		if to, err := a.Location(); err == nil && x.base.Scheme == "http" && to.Scheme == "https" && to.Hostname() == x.base.Hostname() {
			x.base.Scheme, x.base.Host = "https", to.Host
		}
	}
	code, page, err := x.look(ctx)
	if err != nil {
		return "", 0, err
	}
	if code != 207 && code != 401 && x.User != "" && !strings.Contains(x.base.Path, "/remote.php/") {
		// The address of a Nextcloud's own page: its files are further in.
		was := *x.base
		x.base.Path = strings.TrimSuffix(strings.TrimRight(x.base.Path, "/"), "/index.php") + "/remote.php/dav/files/" + x.User
		c, _, err := x.look(ctx)
		if err == nil && c == 401 {
			return "", 0, errLogin
		}
		if err == nil && c == 207 {
			x.base.Path += "/Tandem recordings"
			if code, page, err = x.look(ctx); err != nil {
				return "", 0, err
			}
		} else {
			*x.base = was
		}
	}
	if code == 404 {
		if c, _, err := x.do(ctx, "MKCOL", x.url(), nil, 0); err != nil {
			return "", 0, err
		} else if c != 201 && c != 405 {
			return "", 0, davError(c)
		}
		if code, page, err = x.look(ctx); err != nil {
			return "", 0, err
		}
	}
	if code != 207 {
		if code < 400 || code == 405 {
			return "", 0, errors.New("That address answers, but not as WebDAV storage.")
		}
		return "", 0, davError(code)
	}
	probe := x.url("tandem-check.tmp")
	if c, _, err := x.do(ctx, "PUT", probe, strings.NewReader("Tandem"), 6); err != nil {
		return "", 0, err
	} else if c < 200 || c > 299 {
		return "", 0, davError(c)
	}
	x.do(ctx, "DELETE", probe, nil, 0)
	free := int64(-1)
	if m := quota.FindStringSubmatch(page); m != nil {
		free, _ = strconv.ParseInt(m[1], 10, 64)
	}
	return x.url(), free, nil
}

func (x *dav) size(ctx context.Context, name string) int64 {
	a, err := x.ask(ctx, "HEAD", x.url(name), nil, 0)
	if err != nil {
		return -1
	}
	a.Body.Close()
	if a.StatusCode != 200 {
		return -1
	}
	return a.ContentLength
}

type telling struct {
	r    io.Reader
	at   int64
	tell func(int64)
}

func (t *telling) Read(p []byte) (int, error) {
	n, err := t.r.Read(p)
	t.at += int64(n)
	t.tell(t.at)
	return n, err
}

var nextcloud = regexp.MustCompile(`^(.*/remote\.php/dav)/files/([^/]+)(/.*)?$`)

func (x *dav) put(ctx context.Context, from *os.File, size int64, name string, tell func(int64)) error {
	if m := nextcloud.FindStringSubmatch(x.base.Path); m != nil && size > chunk {
		if used, err := x.pieces(ctx, m[1], m[2], from, size, name, tell); used {
			return err
		}
	}
	from.Seek(0, io.SeekStart)
	c, _, err := x.do(ctx, "PUT", x.url(name), &telling{r: io.LimitReader(from, size), tell: tell}, size, "Content-Type", kindOf(name))
	if err != nil {
		return err
	}
	if c < 200 || c > 299 {
		return davError(c)
	}
	return x.whole(ctx, name, size)
}

func (x *dav) whole(ctx context.Context, name string, size int64) error {
	if n := x.size(ctx, name); n != size && n >= 0 {
		x.remove(ctx, name)
		return errShort
	}
	return nil
}

var held = regexp.MustCompile(`(?s)<[a-zA-Z]*:?response>.*?<[a-zA-Z]*:?href>([^<]*)<.*?</[a-zA-Z]*:?response>`)
var length = regexp.MustCompile(`getcontentlength[^>]*>\s*(\d+)`)

// pieces sends a large file to a Nextcloud bit by bit, and goes on with what an earlier try left there.
func (x *dav) pieces(ctx context.Context, root, user string, from *os.File, size int64, name string, tell func(int64)) (bool, error) {
	id := sha1.Sum([]byte(fmt.Sprint(x.base.Path, "|", name, "|", size)))
	box := *x.base
	box.Path, box.RawPath = root+"/uploads/"+user+"/tandem-"+hex.EncodeToString(id[:8]), ""
	at := box.String()
	goal := []string{"Destination", x.url(name), "OC-Total-Length", fmt.Sprint(size)}
	there := map[string]int64{}
	c, _, err := x.do(ctx, "MKCOL", at, nil, 0, goal...)
	if err != nil {
		return true, err
	}
	switch {
	case c == 405: // it's still there from the last time
		if c, page, err := x.do(ctx, "PROPFIND", at+"/", nil, 0, "Depth", "1"); err == nil && c == 207 {
			for _, m := range held.FindAllStringSubmatch(page, -1) {
				if n := length.FindStringSubmatch(m[0]); n != nil {
					v, _ := strconv.ParseInt(n[1], 10, 64)
					there[path.Base(m[1])] = v
				}
			}
		}
	case c == 401:
		return true, errLogin
	case c == 507:
		return true, errFull
	case c != 201:
		return false, nil // no such door: send it whole
	}
	sent := int64(0)
	for i := 1; sent < size; i++ {
		n := min(chunk, size-sent)
		piece := fmt.Sprintf("%05d", i)
		if there[piece] != n {
			begin := sent
			body := &telling{r: io.NewSectionReader(from, sent, n), tell: func(k int64) { tell(min(begin+k, size-1)) }}
			c, _, err := x.do(ctx, "PUT", at+"/"+piece, body, n, goal...)
			if err != nil {
				return true, err
			}
			if c < 200 || c > 299 {
				return true, davError(c)
			}
		}
		sent += n
	}
	tell(size)
	c, _, err = x.do(ctx, "MOVE", at+"/.file", nil, 0, goal...)
	if err == nil && c >= 200 && c < 300 {
		return true, x.whole(ctx, name, size)
	}
	if err == nil && c != 423 && c < 500 {
		return true, davError(c)
	}
	// Putting a large file together can take the server longer than anything in between waits.
	for i := 0; i < 60; i++ {
		if x.size(ctx, name) == size {
			return true, nil
		}
		select {
		case <-ctx.Done():
			return true, errReach
		case <-time.After(10 * time.Second):
		}
	}
	return true, errShort
}

func (x *dav) remove(ctx context.Context, name string) error {
	c, _, err := x.do(ctx, "DELETE", x.url(name), nil, 0)
	if err != nil {
		return err
	}
	if c == 404 {
		return errMissing
	}
	if c < 200 || c > 299 {
		return davError(c)
	}
	return nil
}

func (x *dav) serve(w http.ResponseWriter, r *http.Request, name string) {
	more := []string{"Accept-Encoding", "identity"}
	if v := r.Header.Get("Range"); v != "" {
		more = append(more, "Range", v)
	}
	a, err := x.ask(r.Context(), r.Method, x.url(name), nil, 0, more...)
	if err != nil {
		fail(w, 502, err)
		return
	}
	defer a.Body.Close()
	if a.StatusCode >= 400 && a.StatusCode != 416 {
		if a.StatusCode == 404 {
			fail(w, 404, errMissing)
		} else {
			fail(w, 502, davError(a.StatusCode))
		}
		return
	}
	h := w.Header()
	for _, k := range []string{"Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified"} {
		if v := a.Header.Get(k); v != "" {
			h.Set(k, v)
		}
	}
	h.Set("Content-Type", kindOf(name))
	w.WriteHeader(a.StatusCode)
	if r.Method != http.MethodHead {
		io.CopyBuffer(w, a.Body, make([]byte, 256<<10))
	}
}
