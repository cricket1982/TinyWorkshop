// TinyWorkshop: replaces Plaits' flash-backed user data with "no user data",
// so the six-op FM engines use the built-in DX7 patch banks.
#ifndef PLAITS_USER_DATA_H_
#define PLAITS_USER_DATA_H_

#include "stmlib/stmlib.h"

namespace plaits {

class UserData {
 public:
  UserData() { }
  ~UserData() { }
  inline const uint8_t* ptr(int slot) const { return NULL; }
};

}  // namespace plaits

#endif  // PLAITS_USER_DATA_H_
