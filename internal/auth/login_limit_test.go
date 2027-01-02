package auth

import (
	"testing"
	"time"
)

func TestLoginRollingWindow(t *testing.T) {
	limits := newLoginLimits()
	now := time.Now()
	limits.now = func() time.Time { return now }
	for range 3 {
		if limits.allow("ip") != 0 {
			t.Fatal("前三次应允许")
		}
	}
	now = now.Add(59 * time.Second)
	if limits.allow("ip") != time.Second || limits.allow("other") != 0 {
		t.Fatal("滚动窗口或独立限额错误")
	}
	now = now.Add(time.Second)
	if limits.allow("ip") != 0 {
		t.Fatal("满一分钟应允许")
	}
	limits.record("account", true)
	limits.record("account", true)
	if limits.extraBits("account") != 2 {
		t.Fatal("连续失败应加强校验")
	}
	limits.record("account", false)
	if limits.extraBits("account") != 0 {
		t.Fatal("成功后应恢复基础难度")
	}
	limits.record("account", true)
	limits.record("account", true)
	now = now.Add(15 * time.Minute)
	if limits.extraBits("account") != 0 {
		t.Fatal("超时应恢复基础难度")
	}
}
