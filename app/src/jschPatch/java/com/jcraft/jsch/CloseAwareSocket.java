package com.jcraft.jsch;

/**
 * Optional callback for sockets whose owner can close the local endpoint
 * independently of the SSH channel. Used to wake a forwarded-channel reader
 * waiting after a directional EOF.
 */
public interface CloseAwareSocket {
  void setCloseListener(Runnable listener);
}
