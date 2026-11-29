package tvapi

import "testing"

func TestNormalizeCode(t *testing.T) {
	cases := map[string]string{"123456": "123456", " 012 345 ": "012345", "123-456": "123456", "12345": "", "1234567": "", "12a456": "", "": "", "１２３４５６": ""}
	for input, want := range cases {
		if got := NormalizeCode(input); got != want {
			t.Errorf("NormalizeCode(%q) = %q，应该是 %q", input, got, want)
		}
	}
}

func TestRandomCode(t *testing.T) {
	for i := 0; i < 200; i++ {
		code, err := randomCode()
		if err != nil {
			t.Fatal(err)
		}
		if NormalizeCode(code) != code {
			t.Fatalf("randomCode() = %q，不是 6 位数字", code)
		}
	}
}
