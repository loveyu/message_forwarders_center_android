//go:build android && cgo

package main

// #include <time.h>
import "C"
import "time"

func init() {
	refreshAndroidTimezone()
}

// refreshAndroidTimezone 读取 Android libc 本地时区覆盖 Go 标准库写死的 UTC 默认值。
func refreshAndroidTimezone() {
	var currentT C.time_t
	var currentTM C.struct_tm
	C.time(&currentT)
	C.localtime_r(&currentT, &currentTM)
	tzOffset := int(currentTM.tm_gmtoff)
	tz := C.GoString(currentTM.tm_zone)
	if tz == "" {
		tz = "LOCAL"
	}
	time.Local = time.FixedZone(tz, tzOffset)
}
