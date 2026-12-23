package app

import (
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"testing"

	"github.com/gin-gonic/gin"
	"moovie/internal/relay"
)

func TestTVRoutesRegister(t *testing.T) {
	// 路由冲突（比如 /api/tv/pair/claim 和 /api/tv/pair/:code）在注册时就会 panic
	gin.SetMode(gin.TestMode)
	router := gin.New()
	(&App{}).tvRoutes(router, router.Group(""), router.Group(""), relay.New())
}

func TestValidTVKey(t *testing.T) {
	p256, _ := ecdh.P256().GenerateKey(rand.Reader)
	der, err := x509.MarshalPKIXPublicKey(p256.PublicKey())
	if err != nil {
		t.Fatal(err)
	}
	if !validTVKey(base64.StdEncoding.EncodeToString(der)) {
		t.Error("P-256 公钥应该通过")
	}
	p384, _ := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	der384, _ := x509.MarshalPKIXPublicKey(&p384.PublicKey)
	for name, key := range map[string]string{"P-384": base64.StdEncoding.EncodeToString(der384), "空": "", "不是 base64": "!!!", "乱码": base64.StdEncoding.EncodeToString([]byte("hello"))} {
		if validTVKey(key) {
			t.Errorf("%s 不应该通过", name)
		}
	}
}
