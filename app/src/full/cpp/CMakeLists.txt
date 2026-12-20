cmake_minimum_required(VERSION 3.22)
project(ax56rf LANGUAGES C)

include(FetchContent)
FetchContent_Declare(libusb
  URL https://github.com/libusb/libusb/releases/download/v1.0.29/libusb-1.0.29.tar.bz2
  URL_HASH SHA256=5977fc950f8d1395ccea9bd48c06b3f808fd3c2c961b44b0c2e6e29fc3a70a85)
FetchContent_MakeAvailable(libusb)
set(LIBUSB ${libusb_SOURCE_DIR}/libusb)

add_library(usb1.0 STATIC
  ${LIBUSB}/core.c ${LIBUSB}/descriptor.c ${LIBUSB}/hotplug.c ${LIBUSB}/io.c
  ${LIBUSB}/strerror.c ${LIBUSB}/sync.c
  ${LIBUSB}/os/linux_usbfs.c ${LIBUSB}/os/linux_netlink.c
  ${LIBUSB}/os/events_posix.c ${LIBUSB}/os/threads_posix.c)
target_include_directories(usb1.0 PRIVATE ${libusb_SOURCE_DIR}/android ${LIBUSB} ${LIBUSB}/os)
target_compile_options(usb1.0 PRIVATE -fvisibility=hidden -pthread)

configure_file(${LIBUSB}/libusb.h ${CMAKE_CURRENT_BINARY_DIR}/include/libusb-1.0/libusb.h COPYONLY)

add_library(ax56rf SHARED rf_jni.c)
target_include_directories(ax56rf PRIVATE ${CMAKE_CURRENT_BINARY_DIR}/include)
target_compile_options(ax56rf PRIVATE -O2 -Wno-unused-function)
target_link_libraries(ax56rf usb1.0 log)
