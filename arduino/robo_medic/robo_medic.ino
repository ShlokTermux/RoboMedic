// RoboMedic Rover - Arduino UNO R3 Firmware (115200 baud, non-blocking millis())

#define IN1 4
#define IN2 5
#define IN3 6
#define IN4 7

#define TRIG_FRONT A2
#define ECHO_FRONT 8
#define TRIG_RIGHT A3
#define ECHO_RIGHT 9
#define TRIG_BACK  A4
#define ECHO_BACK  10
#define TRIG_LEFT  A5
#define ECHO_LEFT  11

#define FORWARD_MS 500
#define REVERSE_MS 500
#define TURN_MS    200

#define OBS_FRONT_CM 12
#define OBS_BACK_CM  12
#define OBS_LEFT_CM  6
#define OBS_RIGHT_CM 6

#define SENSOR_INTERVAL_MS 50
#define PULSE_TIMEOUT_US   25000

enum MoveState {
  STATE_IDLE,
  STATE_FORWARD,
  STATE_BACKWARD,
  STATE_LEFT,
  STATE_RIGHT
};

MoveState currentMove = STATE_IDLE;
unsigned long moveStartMs = 0;
unsigned long moveDurationMs = 0;

unsigned long lastSensorPollMs = 0;
uint8_t currentSensorIdx = 0;

int distFront = 999;
int distRight = 999;
int distBack  = 999;
int distLeft  = 999;

void stopMotors() {
  digitalWrite(IN1, LOW);
  digitalWrite(IN2, LOW);
  digitalWrite(IN3, LOW);
  digitalWrite(IN4, LOW);
  currentMove = STATE_IDLE;
}

void startForward() {
  digitalWrite(IN1, HIGH);
  digitalWrite(IN2, LOW);
  digitalWrite(IN3, HIGH);
  digitalWrite(IN4, LOW);
  currentMove = STATE_FORWARD;
  moveStartMs = millis();
  moveDurationMs = FORWARD_MS;
}

void startBackward() {
  digitalWrite(IN1, LOW);
  digitalWrite(IN2, HIGH);
  digitalWrite(IN3, LOW);
  digitalWrite(IN4, HIGH);
  currentMove = STATE_BACKWARD;
  moveStartMs = millis();
  moveDurationMs = REVERSE_MS;
}

void startLeft() {
  digitalWrite(IN1, LOW);
  digitalWrite(IN2, LOW);
  digitalWrite(IN3, HIGH);
  digitalWrite(IN4, LOW);
  currentMove = STATE_LEFT;
  moveStartMs = millis();
  moveDurationMs = TURN_MS;
}

void startRight() {
  digitalWrite(IN1, HIGH);
  digitalWrite(IN2, LOW);
  digitalWrite(IN3, LOW);
  digitalWrite(IN4, LOW);
  currentMove = STATE_RIGHT;
  moveStartMs = millis();
  moveDurationMs = TURN_MS;
}

int readUltrasonicCm(uint8_t trigPin, uint8_t echoPin) {
  digitalWrite(trigPin, LOW);
  delayMicroseconds(2);
  digitalWrite(trigPin, HIGH);
  delayMicroseconds(10);
  digitalWrite(trigPin, LOW);

  unsigned long duration = pulseIn(echoPin, HIGH, PULSE_TIMEOUT_US);
  if (duration == 0) {
    return 999;
  }
  return (int)(duration * 0.0343f / 2.0f);
}

void pollSensorsNonBlocking() {
  unsigned long now = millis();
  if (now - lastSensorPollMs < SENSOR_INTERVAL_MS) {
    return;
  }
  lastSensorPollMs = now;

  switch (currentSensorIdx) {
    case 0:
      distFront = readUltrasonicCm(TRIG_FRONT, ECHO_FRONT);
      if (distFront < OBS_FRONT_CM && currentMove == STATE_FORWARD) {
        stopMotors();
        Serial.println("w_obs");
      }
      break;
    case 1:
      distRight = readUltrasonicCm(TRIG_RIGHT, ECHO_RIGHT);
      if (distRight < OBS_RIGHT_CM && currentMove == STATE_RIGHT) {
        stopMotors();
        Serial.println("d_obs");
      }
      break;
    case 2:
      distBack = readUltrasonicCm(TRIG_BACK, ECHO_BACK);
      if (distBack < OBS_BACK_CM && currentMove == STATE_BACKWARD) {
        stopMotors();
        Serial.println("s_obs");
      }
      break;
    case 3:
      distLeft = readUltrasonicCm(TRIG_LEFT, ECHO_LEFT);
      if (distLeft < OBS_LEFT_CM && currentMove == STATE_LEFT) {
        stopMotors();
        Serial.println("a_obs");
      }
      break;
  }
  currentSensorIdx = (currentSensorIdx + 1) % 4;
}

void handleSerialCommands() {
  while (Serial.available() > 0) {
    char cmd = (char)Serial.read();
    switch (cmd) {
      case 'w':
        if (distFront < OBS_FRONT_CM) {
          stopMotors();
          Serial.println("w_obs");
        } else {
          startForward();
        }
        break;
      case 's':
        if (distBack < OBS_BACK_CM) {
          stopMotors();
          Serial.println("s_obs");
        } else {
          startBackward();
        }
        break;
      case 'a':
        if (distLeft < OBS_LEFT_CM) {
          stopMotors();
          Serial.println("a_obs");
        } else {
          startLeft();
        }
        break;
      case 'd':
        if (distRight < OBS_RIGHT_CM) {
          stopMotors();
          Serial.println("d_obs");
        } else {
          startRight();
        }
        break;
      case 'x':
        stopMotors();
        break;
      default:
        break;
    }
  }
}

void setup() {
  Serial.begin(115200);

  pinMode(IN1, OUTPUT);
  pinMode(IN2, OUTPUT);
  pinMode(IN3, OUTPUT);
  pinMode(IN4, OUTPUT);
  stopMotors();

  pinMode(TRIG_FRONT, OUTPUT);
  pinMode(TRIG_RIGHT, OUTPUT);
  pinMode(TRIG_BACK, OUTPUT);
  pinMode(TRIG_LEFT, OUTPUT);

  pinMode(ECHO_FRONT, INPUT);
  pinMode(ECHO_RIGHT, INPUT);
  pinMode(ECHO_BACK, INPUT);
  pinMode(ECHO_LEFT, INPUT);
}

void loop() {
  pollSensorsNonBlocking();
  handleSerialCommands();

  if (currentMove != STATE_IDLE && (millis() - moveStartMs >= moveDurationMs)) {
    stopMotors();
  }
}
