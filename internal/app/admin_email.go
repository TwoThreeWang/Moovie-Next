package app

import (
	"strings"

	"github.com/gin-gonic/gin"

	"moovie/internal/auth"
)

func (a *App) adminEmail(c *gin.Context) {
	policy, err := a.Users.EmailPolicy(c.Request.Context())
	if err != nil {
		a.fail(c, err)
		return
	}
	a.adminPage(c, "admin_email.html", "邮箱设置", "email", gin.H{
		"Enabled": policy.Enabled, "Domains": strings.Join(policy.Domains, "\n"),
	})
}

func (a *App) adminEmailSave(c *gin.Context) {
	enabled, domains := c.PostForm("enabled") == "1", c.PostForm("domains")
	policy, err := auth.ParseEmailPolicy(enabled, domains)
	if err != nil {
		auth.Audit(c).Reason = "invalid_policy"
		a.adminPage(c, "admin_email.html", "邮箱设置", "email", gin.H{
			"Enabled": enabled, "Domains": domains, "Error": err.Error(),
		})
		return
	}
	if err := a.Users.SaveEmailPolicy(c.Request.Context(), policy); err != nil {
		a.fail(c, err)
		return
	}
	adminBack(c, "/admin/email", "邮箱设置已保存")
}
