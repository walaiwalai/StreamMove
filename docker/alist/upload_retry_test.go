package quark

import (
	"bytes"
	"context"
	"crypto/md5"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/alist-org/alist/v3/drivers/base"
	"github.com/go-resty/resty/v2"
)

type uploadRoundTripFunc func(*http.Request) (*http.Response, error)

func (f uploadRoundTripFunc) RoundTrip(req *http.Request) (*http.Response, error) {
	return f(req)
}

// 每个测试独占全局客户端，不与真实账号或外部服务建立连接。
func prepareUploadClient(t *testing.T, upload uploadRoundTripFunc) *QuarkOrUC {
	t.Helper()
	previous := base.RestyClient
	t.Cleanup(func() { base.RestyClient = previous })
	transport := uploadRoundTripFunc(func(req *http.Request) (*http.Response, error) {
		if req.URL.Host == "control.example.invalid" {
			return &http.Response{
				StatusCode: http.StatusOK,
				Header:     http.Header{"Content-Type": {"application/json"}},
				Body:       io.NopCloser(strings.NewReader(`{"status":200,"code":0,"data":{"auth_key":"test-key"}}`)),
				Request:    req,
			}, nil
		}
		return upload(req)
	})
	base.RestyClient = resty.NewWithClient(&http.Client{Transport: transport}).
		SetRetryCount(3).SetRetryResetReaders(true).SetTimeout(30 * time.Second).
		SetRetryWaitTime(time.Millisecond).SetRetryMaxWaitTime(time.Millisecond)
	return &QuarkOrUC{conf: Conf{api: "https://control.example.invalid"}}
}

func testUploadPre() UpPreResp {
	var pre UpPreResp
	pre.Data.Bucket = "test"
	pre.Data.UploadUrl = "http://upload.example.invalid"
	pre.Data.ObjKey = "part"
	pre.Data.UploadId = "upload-id"
	pre.Data.TaskId = "task-id"
	return pre
}

// 模拟服务端已读取分片但响应丢失；重试必须携带相同的完整正文。
func TestQuarkUploadRetryPreservesBody(t *testing.T) {
	payload := bytes.Repeat([]byte("video-part-test!"), 65536)
	var bodies [][]byte
	d := prepareUploadClient(t, func(req *http.Request) (*http.Response, error) {
		body, err := io.ReadAll(req.Body)
		if err != nil {
			return nil, err
		}
		bodies = append(bodies, body)
		if len(bodies) == 1 {
			return nil, io.ErrUnexpectedEOF
		}
		sum := md5.Sum(body)
		return &http.Response{
			StatusCode: http.StatusOK,
			Header:     http.Header{"Etag": {hex.EncodeToString(sum[:])}},
			Body:       io.NopCloser(strings.NewReader("")),
			Request:    req,
		}, nil
	})
	// 隐藏 Seek，保持原限速读取流的接口形态。
	reader := struct{ io.Reader }{bytes.NewReader(payload)}
	etag, err := d.upPart(context.Background(), testUploadPre(), "video/mp4", 1, reader)
	if err != nil {
		t.Fatal(err)
	}
	if len(bodies) != 2 {
		t.Fatalf("upload attempts=%d, want 2", len(bodies))
	}
	for attempt, body := range bodies {
		if !bytes.Equal(body, payload) {
			t.Fatalf("retry body mismatch at attempt %d: bytes=%d, want %d", attempt+1, len(body), len(payload))
		}
	}
	sum := md5.Sum(payload)
	if etag != hex.EncodeToString(sum[:]) {
		t.Fatalf("unexpected ETag: %s", etag)
	}
}

// 无有效分片时不得向存储端发送空请求。
func TestQuarkUploadRejectsEmptyPart(t *testing.T) {
	d := prepareUploadClient(t, func(req *http.Request) (*http.Response, error) {
		t.Fatal("empty part reached upload endpoint")
		return nil, io.ErrUnexpectedEOF
	})
	_, err := d.upPart(context.Background(), testUploadPre(), "video/mp4", 1, bytes.NewReader(nil))
	if err == nil || !strings.Contains(err.Error(), "empty part 1") {
		t.Fatalf("expected empty-part error, got %v", err)
	}
}

type failedPartReader struct{ err error }

func (r failedPartReader) Read([]byte) (int, error) { return 0, r.err }

// 读取失败必须原样传播，不能把不完整输入当作上传成功。
func TestQuarkUploadPropagatesReadFailure(t *testing.T) {
	want := errors.New("part read failed")
	d := prepareUploadClient(t, func(req *http.Request) (*http.Response, error) {
		t.Fatal("failed read reached upload endpoint")
		return nil, io.ErrUnexpectedEOF
	})
	_, err := d.upPart(context.Background(), testUploadPre(), "video/mp4", 1, failedPartReader{want})
	if !errors.Is(err, want) {
		t.Fatalf("read failure was lost: %v", err)
	}
}

// 持续网络故障仍受原重试次数约束，每次正文保持完整。
func TestQuarkUploadKeepsRetryBudget(t *testing.T) {
	payload := []byte("complete-part")
	attempts := 0
	d := prepareUploadClient(t, func(req *http.Request) (*http.Response, error) {
		body, err := io.ReadAll(req.Body)
		if err != nil {
			return nil, err
		}
		attempts++
		if !bytes.Equal(body, payload) {
			t.Fatalf("retry body mismatch: %q", body)
		}
		return nil, io.ErrUnexpectedEOF
	})
	_, err := d.upPart(context.Background(), testUploadPre(), "video/mp4", 1,
		struct{ io.Reader }{bytes.NewReader(payload)})
	if err == nil || attempts != 4 {
		t.Fatalf("attempts=%d error=%v, want four attempts then failure", attempts, err)
	}
}
