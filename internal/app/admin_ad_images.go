package app

import (
	"bytes"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/ads"
	"moovie/internal/httpx"
)

// 图片上传的整个 multipart 请求也必须有限制，包括 CSRF 中间件读取表单时。
func limitAdImageUpload(c *gin.Context) {
	if c.Request.Method == http.MethodPost && c.Request.URL.Path == "/admin/ads/images" {
		const maxBody = ads.MaxImageBytes + (64 << 10)
		if c.Request.ContentLength > maxBody {
			httpx.Error(c, http.StatusRequestEntityTooLarge, "图片不能超过 4 MB")
			return
		}
		c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, maxBody)
	}
	c.Next()
}

func (a *App) adminAdImageUpload(c *gin.Context) {
	if err := c.Request.ParseMultipartForm(ads.MaxImageBytes); err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) || errors.Is(err, multipart.ErrMessageTooLarge) {
			httpx.Error(c, http.StatusRequestEntityTooLarge, "图片不能超过 4 MB")
			return
		}
		httpx.Error(c, http.StatusBadRequest, "请选择要上传的图片")
		return
	}
	defer c.Request.MultipartForm.RemoveAll()
	file, header, err := c.Request.FormFile("image")
	if err != nil {
		httpx.Error(c, http.StatusBadRequest, "请选择要上传的图片")
		return
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, ads.MaxImageBytes+1))
	if err != nil {
		a.fail(c, err)
		return
	}
	if len(data) > ads.MaxImageBytes {
		httpx.Error(c, http.StatusRequestEntityTooLarge, "图片不能超过 4 MB")
		return
	}
	image, err := a.Ads.UploadImage(c.Request.Context(), header.Filename, data)
	if err != nil {
		if isAdInputError(err) {
			httpx.Error(c, http.StatusBadRequest, err.Error())
			return
		}
		a.fail(c, err)
		return
	}
	if httpx.IsHTMX(c) {
		c.Header("Cache-Control", "no-store")
		a.render.Partial(c, "ad_image_item", gin.H{"Image": image})
		return
	}
	adminBackTo(c, "/admin/ads", "图片已上传", "ad-images")
}

func (a *App) adminAdImageDelete(c *gin.Context) {
	imageURL := ads.ImagePrefix + c.Param("key")
	if a.isCommunityImageInUse(c.Request.Context(), imageURL) {
		httpx.Error(c, http.StatusConflict, "图片正在被微信群二维码引用，请先更换或清空后再删除")
		return
	}
	err := a.Ads.DeleteImage(c.Request.Context(), imageURL)
	if errors.Is(err, ads.ErrImageInUse) {
		httpx.Error(c, http.StatusConflict, err.Error())
		return
	}
	if err != nil && !errors.Is(err, ads.ErrImageNotFound) {
		a.fail(c, err)
		return
	}
	if httpx.IsHTMX(c) {
		c.Status(http.StatusNoContent)
		return
	}
	adminBackTo(c, "/admin/ads", "图片已删除", "ad-images")
}

// adImage 直接提供上传图片的站内相对地址，文件名由服务端生成，类型取自上传校验。
func (a *App) adImage(c *gin.Context) {
	key := c.Param("key")
	data, contentType, err := a.Ads.ReadImage(c.Request.Context(), ads.ImagePrefix+key)
	if errors.Is(err, ads.ErrImageNotFound) {
		c.Header("Cache-Control", "no-store")
		c.Status(http.StatusNotFound)
		return
	}
	if err != nil {
		a.fail(c, err)
		return
	}
	c.Header("Content-Type", contentType)
	c.Header("Content-Security-Policy", "default-src 'none'")
	c.Header("Cache-Control", "public, no-cache")
	c.Header("ETag", `"`+key+`"`)
	http.ServeContent(c.Writer, c.Request, key, time.Time{}, bytes.NewReader(data))
}
