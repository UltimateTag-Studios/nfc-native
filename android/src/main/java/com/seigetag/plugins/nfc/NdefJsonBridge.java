package com.seigetag.plugins.nfc;

import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Converts NDEF messages to/from the JSON record shape used by the Capacitor bridge. */
final class NdefJsonBridge {

    private NdefJsonBridge() {}

    static JSArray recordsToJson(NdefMessage message) {
        JSArray records = new JSArray();
        if (message == null) {
            return records;
        }
        for (NdefRecord record : message.getRecords()) {
            records.put(recordToJson(record));
        }
        return records;
    }

    static NdefMessage messageFromJson(JSArray recordsArray) throws Exception {
        if (recordsArray.length() == 0) {
            return clearedNdefMessage();
        }
        List<NdefRecord> records = new ArrayList<>();
        for (int i = 0; i < recordsArray.length(); i++) {
            JSONObject recordObject = recordsArray.getJSONObject(i);
            records.add(recordFromJson(recordObject));
        }
        return new NdefMessage(records.toArray(new NdefRecord[0]));
    }

    private static NdefMessage clearedNdefMessage() {
        return new NdefMessage(
            new NdefRecord[] {
                new NdefRecord(NdefRecord.TNF_EMPTY, new byte[0], new byte[0], new byte[0])
            });
    }

    private static JSObject recordToJson(NdefRecord record) {
        JSObject json = new JSObject();
        json.put("tnf", record.getTnf());
        json.put("type", bytesToJsArray(record.getType()));
        json.put("id", bytesToJsArray(record.getId()));
        json.put("payload", bytesToJsArray(record.getPayload()));
        return json;
    }

    private static NdefRecord recordFromJson(JSONObject recordObject) throws Exception {
        int tnf = recordObject.optInt("tnf", NdefRecord.TNF_MIME_MEDIA);
        byte[] type = jsonArrayToBytes(recordObject.optJSONArray("type"));
        byte[] id = jsonArrayToBytes(recordObject.optJSONArray("id"));
        byte[] payload = jsonArrayToBytes(recordObject.optJSONArray("payload"));

        if (tnf == NdefRecord.TNF_MIME_MEDIA && type.length > 0) {
            String mimeType = new String(type, StandardCharsets.US_ASCII);
            return NdefRecord.createMime(mimeType, payload);
        }

        return new NdefRecord((short) tnf, type, id, payload);
    }

    private static JSArray bytesToJsArray(byte[] bytes) {
        JSArray array = new JSArray();
        if (bytes == null) {
            return array;
        }
        for (byte value : bytes) {
            array.put(value & 0xff);
        }
        return array;
    }

    private static byte[] jsonArrayToBytes(JSONArray array) throws Exception {
        if (array == null) {
            return new byte[0];
        }
        byte[] bytes = new byte[array.length()];
        for (int i = 0; i < array.length(); i++) {
            bytes[i] = (byte) array.getInt(i);
        }
        return bytes;
    }
}
