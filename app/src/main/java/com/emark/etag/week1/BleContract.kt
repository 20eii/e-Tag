package com.emark.etag.week1

import java.util.UUID

object BleContract {
    val SERVICE_UUID: UUID = UUID.fromString("7e570001-7e57-4a47-8e10-544147000001")
    const val MANUFACTURER_ID = 0x0E47
    const val PROTOCOL_VERSION: Byte = 1
    const val DEVICE_NAME_PREFIX = "ETAG"
}
