package apk.microspec;

import android.app.admin.DeviceAdminReceiver;

/** The device-admin component control.lock binds to call lockNow(). It declares only force-lock in
 *  xml/device_admin, so granting it adds screen-lock and nothing else. The system instantiates it, so it
 *  is public. */
public class AdminReceiver extends DeviceAdminReceiver {
}
