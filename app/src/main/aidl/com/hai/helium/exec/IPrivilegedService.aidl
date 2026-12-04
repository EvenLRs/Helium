package com.hai.helium.exec;

import com.hai.helium.exec.PrivRequest;
import com.hai.helium.exec.PrivResult;

interface IPrivilegedService {
    int getVersion();
    PrivResult execute(in PrivRequest req);
    int queryOpStatus(in PrivRequest req);
}
