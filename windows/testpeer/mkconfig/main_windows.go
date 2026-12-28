// mkconfig pairs with the stand-in phone the way a person would, by running DirDuo Drive's own code, and saves the result.
// args: address, letter. Only for the build machine.
package main

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"unsafe"

	"dirduo.com/drive/peer"
	"golang.org/x/sys/windows"
)

func main() {
	cert, key, _ := peer.NewIdentity()
	id, _ := peer.LoadIdentity(cert, key)
	p, err := peer.Pair(id, os.Args[1], "Build PC", func(p peer.Peer, code string) bool { fmt.Println(p.Name, code); return true })
	if err != nil || p == nil {
		fmt.Println("pairing failed:", err)
		os.Exit(1)
	}
	in := windows.DataBlob{Size: uint32(len(key)), Data: &key[0]}
	var out windows.DataBlob
	if err := windows.CryptProtectData(&in, nil, nil, 0, nil, windows.CRYPTPROTECT_UI_FORBIDDEN, &out); err != nil {
		panic(err)
	}
	b, _ := json.Marshal(map[string]any{"cert": cert, "key": unsafe.Slice(out.Data, out.Size),
		"devices": []map[string]any{{"fingerprint": p.Fingerprint, "name": p.Name, "letter": os.Args[2], "auto": true, "addr": os.Args[1]}}})
	os.MkdirAll(os.Getenv("DIRDUO_DATA"), 0o700)
	if err := os.WriteFile(filepath.Join(os.Getenv("DIRDUO_DATA"), "config.json"), b, 0o600); err != nil {
		panic(err)
	}
}
