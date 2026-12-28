// Package web serves the production React build embedded in the demo.
package web

import (
	"embed"
	"io/fs"
	"net/http"
)

//go:embed dist/index.html dist/app.css dist/app.js
var bundle embed.FS

func Handler() http.Handler {
	root, err := fs.Sub(bundle, "dist")
	if err != nil {
		panic(err)
	}
	return http.FileServerFS(root)
}
