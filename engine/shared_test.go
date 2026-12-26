package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"math/rand"
	"net/http"
	"net/http/httptest"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"
)

// cloud is as much of a WebDAV storage as Tandem needs, with Nextcloud's way of taking large files.
type cloud struct {
	mu      sync.Mutex
	files   map[string][]byte
	folders map[string]bool
	next    bool // it's a Nextcloud
	full    bool
	breakAt int // the piece that fails once
	pieces  int
}

func (c *cloud) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if u, p, _ := r.BasicAuth(); u != "me" || p != "secret" {
		w.WriteHeader(401)
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	p := path.Clean(r.URL.Path)
	switch r.Method {
	case "PROPFIND":
		if !c.folders[p] {
			w.WriteHeader(404)
			return
		}
		w.WriteHeader(207)
		fmt.Fprintf(w, `<d:multistatus xmlns:d="DAV:"><d:response><d:href>%s/</d:href><d:propstat><d:prop><d:quota-available-bytes>123456789</d:quota-available-bytes></d:prop></d:propstat></d:response>`, p)
		for k, v := range c.files {
			if path.Dir(k) == p {
				fmt.Fprintf(w, `<d:response><d:href>%s</d:href><d:propstat><d:prop><d:getcontentlength>%d</d:getcontentlength></d:prop></d:propstat></d:response>`, k, len(v))
			}
		}
		fmt.Fprint(w, `</d:multistatus>`)
	case "MKCOL":
		switch {
		case c.folders[p]:
			w.WriteHeader(405)
		case !c.folders[path.Dir(p)] && !strings.Contains(p, "/uploads/"):
			w.WriteHeader(409)
		default:
			c.folders[p] = true
			w.WriteHeader(201)
		}
	case "PUT":
		b, err := io.ReadAll(r.Body)
		if err != nil {
			return
		}
		if c.full && len(b) > 10 {
			w.WriteHeader(507)
			return
		}
		if strings.Contains(p, "/uploads/") {
			if c.pieces++; c.pieces == c.breakAt {
				w.WriteHeader(502)
				return
			}
		}
		if !c.folders[path.Dir(p)] {
			w.WriteHeader(409)
			return
		}
		c.files[p] = b
		w.WriteHeader(201)
	case "MOVE":
		d := path.Dir(p)
		names := []string{}
		for k := range c.files {
			if path.Dir(k) == d {
				names = append(names, k)
			}
		}
		sort.Strings(names)
		var all []byte
		for _, k := range names {
			all = append(all, c.files[k]...)
			delete(c.files, k)
		}
		delete(c.folders, d)
		to, _ := http.NewRequest("GET", r.Header.Get("Destination"), nil)
		c.files[to.URL.Path] = all
		w.WriteHeader(201)
	case "DELETE":
		if c.files[p] == nil {
			w.WriteHeader(404)
			return
		}
		delete(c.files, p)
		w.WriteHeader(204)
	default:
		b, ok := c.files[p]
		if !ok {
			w.WriteHeader(404)
			return
		}
		http.ServeContent(w, r, "x.ts", testTime, bytes.NewReader(b))
	}
}

var testTime = time.Unix(1_700_000_000, 0)

type door struct {
	t   *testing.T
	url string
}

func (d door) ask(method, at string, body any, more ...string) (int, string, http.Header) {
	d.t.Helper()
	var b io.Reader
	if body != nil {
		j, _ := json.Marshal(body)
		b = bytes.NewReader(j)
	}
	q, _ := http.NewRequest(method, d.url+at, b)
	for i := 0; i+1 < len(more); i += 2 {
		q.Header.Set(more[i], more[i+1])
	}
	a, err := http.DefaultClient.Do(q)
	if err != nil {
		d.t.Fatal(err)
	}
	defer a.Body.Close()
	s, _ := io.ReadAll(a.Body)
	return a.StatusCode, string(s), a.Header
}

func film(t *testing.T, n int) (string, []byte) {
	b := make([]byte, n)
	rand.New(rand.NewSource(1)).Read(b)
	f := filepath.Join(t.TempDir(), "News & more 100%.ts")
	os.WriteFile(f, b, 0o600)
	return f, b
}

// all goes through what the app does with a storage.
func all(t *testing.T, s share, size int, look func(string) []byte) door {
	srv := httptest.NewServer(sharedMux())
	t.Cleanup(srv.Close)
	d := door{t, srv.URL}
	if c, b, _ := d.ask("POST", "/a", s); c != 200 {
		t.Fatal(c, b)
	}
	c, b, _ := d.ask("POST", "/a/check", nil)
	if c != 200 {
		t.Fatal(c, b)
	}
	t.Log(b)
	f, want := film(t, size)
	name := "News%20&%20more%20%C3%A9%20100%25.ts"
	c, b, _ = d.ask("POST", "/a/move/"+name+"?from="+strings.NewReplacer("%", "%25", " ", "%20", "&", "%26", "\\", "/").Replace(f), nil)
	if c != 200 || !strings.HasSuffix(b, "ok\n") {
		t.Fatal(c, b)
	}
	if look != nil && !bytes.Equal(look("News & more é 100%.ts"), want) {
		t.Fatal("arrived different")
	}
	c, b, h := d.ask("GET", "/a/file/"+name, nil)
	if c != 200 || b != string(want) || h.Get("Content-Type") != "video/mp2t" {
		t.Fatal("whole", c, len(b), h)
	}
	c, b, h = d.ask("GET", "/a/file/"+name, nil, "Range", "bytes=1000-1999")
	if c != 206 || b != string(want[1000:2000]) || h.Get("Content-Range") != fmt.Sprintf("bytes 1000-1999/%d", size) {
		t.Fatal("part", c, len(b), h)
	}
	if c, b, _ = d.ask("GET", "/a/file/"+name, nil, "Range", fmt.Sprintf("bytes=%d-", size-5)); c != 206 || b != string(want[size-5:]) {
		t.Fatal("end", c, len(b))
	}
	if c, _, _ = d.ask("DELETE", "/a/file/"+name, nil); c != 200 {
		t.Fatal("delete", c)
	}
	if c, _, _ = d.ask("GET", "/a/file/"+name, nil); c != 404 {
		t.Fatal("still there", c)
	}
	if c, _, _ = d.ask("DELETE", "/a/file/"+name, nil); c != 200 {
		t.Fatal("deleting twice", c)
	}
	if c, _, _ = d.ask("GET", "/a/file/..%2Fx", nil); c != 404 {
		t.Fatal("a way out of the folder", c)
	}
	return d
}

func TestWebDAV(t *testing.T) {
	c := &cloud{files: map[string][]byte{}, folders: map[string]bool{"/dav": true}}
	srv := httptest.NewServer(c)
	defer srv.Close()
	all(t, share{srv.URL + "/dav/TV recordings/", "me", "secret"}, 3_000_000, func(n string) []byte { return c.files["/dav/TV recordings/"+n] })
}

func TestNextcloud(t *testing.T) {
	was := chunk
	chunk = 1 << 20
	defer func() { chunk = was }()
	c := &cloud{next: true, files: map[string][]byte{}, folders: map[string]bool{"/remote.php/dav/files/me": true}}
	srv := httptest.NewServer(c)
	defer srv.Close()
	// Only the address people see in their browser.
	d := all(t, share{srv.URL + "/index.php", "me", "secret"}, 5_500_000, func(n string) []byte { return c.files["/remote.php/dav/files/me/Tandem recordings/"+n] })
	if c.pieces != 6 {
		t.Fatal("pieces", c.pieces)
	}
	// A connection that breaks goes on with the piece that was missing.
	c.pieces, c.breakAt = 0, 4
	f, want := film(t, 5_500_000)
	at := "/a/move/b.ts?from=" + strings.NewReplacer("%", "%25", " ", "%20", "&", "%26", "\\", "/").Replace(f)
	if _, b, _ := d.ask("POST", at, nil); !strings.HasSuffix(b, "answered 502.\n") {
		t.Fatal(b)
	}
	if _, b, _ := d.ask("POST", at, nil); !strings.HasSuffix(b, "ok\n") {
		t.Fatal(b)
	}
	if c.pieces != 7 {
		t.Fatal("sent again", c.pieces)
	}
	if !bytes.Equal(c.files["/remote.php/dav/files/me/Tandem recordings/b.ts"], want) {
		t.Fatal("put together wrong")
	}
	// Its answer got lost: it's there already.
	if _, b, _ := d.ask("POST", at, nil); b != "ok\n" || c.pieces != 7 {
		t.Fatal(b, c.pieces)
	}
	c.files["/remote.php/dav/files/me/Tandem recordings/other.ts"] = []byte("someone else's")
	if _, b, _ := d.ask("POST", strings.Replace(at, "b.ts", "other.ts", 1), nil); b != "taken\n" {
		t.Fatal(b)
	}
	c.full = true
	if _, b, _ := d.ask("POST", strings.Replace(at, "b.ts", "c.ts", 1), nil); b != errFull.Error()+"\n" {
		t.Fatal(b)
	}
}

func TestToHTTPS(t *testing.T) {
	c := &cloud{files: map[string][]byte{}, folders: map[string]bool{"/dav": true}}
	safe := httptest.NewTLSServer(c)
	defer safe.Close()
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, safe.URL+r.URL.Path, http.StatusMovedPermanently)
	}))
	defer plain.Close()
	x, _ := open(share{plain.URL + "/dav", "me", "secret"})
	if _, _, err := x.check(context.Background()); err != errTrust {
		t.Fatal("a certificate nobody vouches for", err)
	}
	was := web.Transport
	web.Transport = safe.Client().Transport
	defer func() { web.Transport = was }()
	x, _ = open(share{plain.URL + "/dav", "me", "secret"})
	if at, _, err := x.check(context.Background()); err != nil || at != safe.URL+"/dav" {
		t.Fatal(at, err)
	}
}

func TestSharedWords(t *testing.T) {
	c := &cloud{files: map[string][]byte{}, folders: map[string]bool{"/dav": true}}
	srv := httptest.NewServer(c)
	defer srv.Close()
	page := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "hello") }))
	defer page.Close()
	for _, x := range []struct {
		s    share
		want string
	}{
		{share{srv.URL + "/dav", "me", "wrong"}, errLogin.Error()},
		{share{srv.URL + "/no/such/dir", "me", "secret"}, errFolder.Error()},
		{share{page.URL, "", ""}, "That address answers, but not as WebDAV storage."},
		{share{"http://127.0.0.1:1/x", "", ""}, errReach.Error()},
		{share{"smb://127.0.0.1:1/x", "", ""}, errReach.Error()},
	} {
		r, err := open(x.s)
		if err == nil {
			_, _, err = r.check(context.Background())
		}
		if err == nil || err.Error() != x.want {
			t.Error(x.s.Address, err)
		}
	}
	for a, want := range map[string]string{`\\NAS\Video\TV shows\`: "NAS|Video|TV shows", "smb://10.0.0.2/a": "10.0.0.2|a|", "10.0.0.2/a/b/c": "10.0.0.2|a|b/c", "SMB:\\\\x": "x||"} {
		r, err := open(share{Address: a})
		if s, ok := r.(*smb); err != nil || !ok || s.host+"|"+s.name+"|"+s.folder != want {
			t.Error(a, r, err)
		}
	}
}

// local is a folder on this computer in place of a shared one.
type local struct {
	root string
	snap *int // breaks off after this many writes
}

func (l local) p(n string) string                      { return filepath.Join(l.root, n) }
func (l local) MkdirAll(n string, m os.FileMode) error { return os.MkdirAll(l.p(n), m) }
func (l local) Stat(n string) (os.FileInfo, error)     { return os.Stat(l.p(n)) }
func (l local) Rename(a, b string) error               { return os.Rename(l.p(a), l.p(b)) }
func (l local) Remove(n string) error                  { return os.Remove(l.p(n)) }
func (l local) room(string) int64                      { return 77 }
func (l local) close()                                 {}
func (l local) OpenFile(n string, f int, m os.FileMode) (diskFile, error) {
	x, err := os.OpenFile(l.p(n), f, m)
	if err != nil {
		return nil, err
	}
	return shaky{x, l.snap}, nil
}

type shaky struct {
	*os.File
	left *int
}

func (s shaky) Write(b []byte) (int, error) {
	if *s.left--; *s.left == 0 {
		return 0, io.ErrUnexpectedEOF
	}
	return s.File.Write(b)
}

func TestSharedFolder(t *testing.T) {
	root := t.TempDir()
	never := -1
	x := &smb{host: "nas", name: "Video", folder: "TV/Tandem", open: func(context.Context) (disk, error) { return local{root, &never}, nil }}
	ctx := context.Background()
	if a, free, err := x.check(ctx); a != "smb://nas/Video/TV/Tandem" || free != 77 || err != nil {
		t.Fatal(a, free, err)
	}
	if l, _ := os.ReadDir(filepath.Join(root, "TV", "Tandem")); len(l) != 0 {
		t.Fatal("left something behind", l)
	}
	f, want := film(t, 5_300_000)
	from, _ := os.Open(f)
	defer from.Close()
	if err := x.put(ctx, from, int64(len(want)), "a.ts", func(int64) {}); err != nil {
		t.Fatal(err)
	}
	here := filepath.Join(root, "TV", "Tandem", "a.ts")
	if b, _ := os.ReadFile(here); !bytes.Equal(b, want) {
		t.Fatal("arrived different")
	}
	// Breaks off after three pieces, then goes on from there.
	three := 4
	x.open = func(context.Context) (disk, error) { return local{root, &three}, nil }
	if err := x.put(ctx, from, int64(len(want)), "b.ts", func(int64) {}); err != errReach {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(root, "TV", "Tandem", "b.ts")); err == nil {
		t.Fatal("half a file has the whole one's name")
	}
	first := int64(0)
	if err := x.put(ctx, from, int64(len(want)), "b.ts", func(n int64) {
		if first == 0 {
			first = n
		}
	}); err != nil || first != 3<<20 {
		t.Fatal(err, first)
	}
	if b, _ := os.ReadFile(filepath.Join(root, "TV", "Tandem", "b.ts")); !bytes.Equal(b, want) {
		t.Fatal("put together wrong")
	}
	for _, c := range []struct{ ask, want string }{{"", string(want)}, {"bytes=2000000-4000000", string(want[2_000_000:4_000_001])}, {"bytes=-100", string(want[len(want)-100:])}} {
		q := httptest.NewRequest("GET", "/", nil)
		if c.ask != "" {
			q.Header.Set("Range", c.ask)
		}
		w := httptest.NewRecorder()
		x.serve(w, q, "a.ts")
		if w.Body.String() != c.want {
			t.Fatal(c.ask, w.Code, w.Body.Len())
		}
	}
	if err := x.remove(ctx, "a.ts"); err != nil {
		t.Fatal(err)
	}
	if err := x.remove(ctx, "a.ts"); err != errMissing {
		t.Fatal(err)
	}
}

// Needs a real share: SMB_TEST=address SMB_USER= SMB_PASS=
func TestSMB(t *testing.T) {
	a := os.Getenv("SMB_TEST")
	if a == "" {
		t.Skip("no share given")
	}
	all(t, share{a, os.Getenv("SMB_USER"), os.Getenv("SMB_PASS")}, 9_000_000, nil)
}
